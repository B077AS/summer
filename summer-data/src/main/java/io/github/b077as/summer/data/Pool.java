package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.HealthCheck;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.core.Named;
import io.github.b077as.summer.core.Signals;
import io.github.b077as.summer.core.PreDispose;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Connections kept and reused. Every limit is finite: how many there are, how long a caller waits for one, and how old one
 * gets. A connection goes back clean: statements closed, an unfinished transaction rolled back. One whose schema, catalog,
 * network timeout or the like was set is not used again. What SQL itself sets ({@code set search_path}) is not noticed.
 */
@Component
public final class Pool implements DataSource, Named<DataSource>, HealthCheck, Measured, Signals, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(Pool.class.getName());
    /** Idle longer than this, a connection is asked whether it still works before it is handed out. */
    private static final long CHECK_AFTER = TimeUnit.SECONDS.toNanos(2);

    private static final List<String> KNOWN = List.of("jdbc:postgresql:", "jdbc:mysql:", "jdbc:mariadb:", "jdbc:sqlite:", "jdbc:h2:");

    record Physical(Connection connection, long opened, long returned) { }

    private final String url;
    private final Properties properties = new Properties();
    private final Driver driver;
    private final int size;
    private final long wait;
    private final long lifetime;
    private final Semaphore free;
    private final ConcurrentLinkedDeque<Physical> idle = new ConcurrentLinkedDeque<>();
    private final Set<PooledConnection> borrowed = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;
    private final LongAdder timeouts = new LongAdder();
    /** Of several databases, which one. */
    private String database = "main";
    /** Its property and its size, for whoever finds none free. */
    private final String setting;
    /** Further pools of the same database, by name. Each has its own connections; all else is this one's. */
    private final Map<String, Pool> named = new LinkedHashMap<>();
    /** The one in use here: {@link Tx#pool} or {@link Db#on}. */
    static final ScopedValue<String> NAME = ScopedValue.newInstance();
    /** SQLite has one writer. Its own way of waiting polls and is not fair, so under load some callers never get a turn. */
    private final Semaphore writer = new Semaphore(1, true);

    /** Rows being read one by one. {@code outer} is what was being read already, perhaps in another database. */
    record Reading(Pool pool, Connection connection, boolean alone, boolean blocksWriters, Reading outer) {
        static boolean any(java.util.function.Predicate<Reading> what) {
            for (Reading r = READING.isBound() ? READING.get() : null; r != null; r = r.outer) if (what.test(r)) return true;
            return false;
        }
    }

    static final ScopedValue<Reading> READING = ScopedValue.newInstance();

    void lockWriter() throws SQLException {
        if (Reading.any(r -> r.pool() == this && r.blocksWriters())) {
            throw new SQLException("SQLite cannot write while each(...) is reading on another connection: put both in one transaction (@Tx), or use journal_mode=WAL");
        }
        try {
            if (writer.tryAcquire(wait, TimeUnit.NANOSECONDS)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while waiting to write", e);
        }
        throw new SQLTransientConnectionException("SQLite has one writer and it was busy for " + wait / 1_000_000
                + " ms. A Transaction.separately inside a transaction that writes cannot get a turn");
    }

    void unlockWriter() { writer.release(); }

    public Pool(@Config("db.url") String url, @Config("db.user") @Default("") String user,
                @Config("db.password") @Default("") String password, @Config("db.pool.size") @Default("10") int size,
                @Config("db.pool.wait") @Default("5s") Duration wait, @Config("db.pool.lifetime") @Default("30m") Duration lifetime,
                @Config("db.pools") Map<String, Integer> pools) {
        if (size < 1) throw new IllegalArgumentException("db.pool.size is at least 1");
        if (KNOWN.stream().noneMatch(url::startsWith)) {
            // only its kind, and only if it looks like one: the rest may hold a password
            var kind = java.util.regex.Pattern.compile("jdbc:[A-Za-z0-9_+-]+(?=:)").matcher(url);
            throw new IllegalArgumentException("db.url: Summer works with PostgreSQL, MySQL, MariaDB, SQLite and H2 (" + String.join(", ", KNOWN) + "), not with "
                    + (kind.lookingAt() ? kind.group() : "a URL that does not begin with jdbc:<kind>:"));
        }
        this.url = url.startsWith("jdbc:h2:") && !url.toUpperCase(java.util.Locale.ROOT).contains("DATABASE_TO_") ? url + ";DATABASE_TO_LOWER=TRUE" : url;
        url = this.url;
        // the server's "Detail: Key (email)=(...) already exists" would put people's data into logs
        if (url.startsWith("jdbc:postgresql:") && !url.contains("logServerErrorDetail")) properties.setProperty("logServerErrorDetail", "false");
        // values go to the server apart from the SQL: a driver that writes them into the text itself escapes backslashes
        // for a mode Summer turns off, and stored them doubled
        if (mysql() && url.toLowerCase(java.util.Locale.ROOT).contains("useserverprepstmts=false")) {
            throw new IllegalArgumentException("db.url: useServerPrepStmts=false makes the driver write values into the SQL, escaped for "
                    + "another sql_mode than the one set here: leave it out");
        }
        if (mysql() && !url.contains("useServerPrepStmts")) {
            properties.setProperty("useServerPrepStmts", "true");
            if (!url.contains("cachePrepStmts")) properties.setProperty("cachePrepStmts", "true");
        }
        // PostgreSQL's driver waits 10 s for a server that does not answer, MySQL's for ever
        if (mysql() && !url.contains("connectTimeout")) properties.setProperty("connectTimeout", "10000");
        if (!user.isEmpty()) properties.setProperty("user", user);
        if (!password.isEmpty()) properties.setProperty("password", password);
        this.size = size;
        this.wait = wait.toNanos();
        this.lifetime = lifetime.toNanos();
        this.free = new Semaphore(size, true);
        this.setting = "db.pool.size=" + size;
        try {
            this.driver = DriverManager.getDriver(url);
        } catch (SQLException e) {
            // the URL may hold a password, so only its kind is named
            throw new DataException("no JDBC driver for " + kind() + ": add it to the application's dependencies", e);
        }
        pools.forEach((name, connections) -> named.put(name, new Pool(this, name, connections)));
    }

    private Pool(Pool main, String name, int size) {
        if (size < 1) throw new IllegalArgumentException("db.pools." + name + " is at least 1");
        this.url = main.url;
        this.driver = main.driver;
        this.properties.putAll(main.properties);
        // the name the server shows for its connections, in pg_stat_activity
        if (url.startsWith("jdbc:postgresql:") && !url.contains("ApplicationName")) properties.setProperty("ApplicationName", name);
        this.size = size;
        this.wait = main.wait;
        this.lifetime = main.lifetime;
        this.free = new Semaphore(size, true);
        this.setting = "db.pools." + name + "=" + size;
    }

    /** A pool for code that does not use the container. */
    public static Pool of(String url, String user, String password, int size) {
        return new Pool(url, user, password, size, Duration.ofSeconds(5), Duration.ofMinutes(30), Map.of());
    }

    /**
     * For the generated wiring: two {@code db.*} groups set to the same database would each take the other's tables for
     * ones that are gone.
     */
    public void apartFrom(Pool other) {
        if (url.equals(other.url) && properties.getProperty("user", "").equals(other.properties.getProperty("user", ""))) {
            throw new IllegalStateException("two of the application's databases are one and the same (" + kind() + "): give each its own url");
        }
    }

    /** For the generated wiring: a name in {@code @Tx(pool)} that no database has is a typing mistake or a missing setting. */
    public static void named(String name, String where, Pool... databases) {
        for (Pool pool : databases) if (pool.named.containsKey(name)) return;
        throw new IllegalStateException(where + ": there is no pool \"" + name + "\": set db.pools." + name + " to how many connections it may have");
    }

    /** One of {@code db.pools}, for code that always wants that one, whatever {@link Tx#pool} says. */
    @Override public DataSource named(String name) {
        known(name);
        return named.get(name);
    }

    void known(String name) {
        if (!named.containsKey(name)) throw new IllegalArgumentException("there is no pool \"" + name + "\": set db.pools." + name + " to how many connections it may have");
    }

    String kind() {
        int second = url.indexOf(':', 5);
        return second < 0 ? "this URL" : url.substring(0, second);
    }

    boolean sqlite() { return url.startsWith("jdbc:sqlite:"); }

    /** MySQL or MariaDB, whichever driver is used. */
    boolean mysql() { return url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:"); }

    /**
     * Makes MySQL and MariaDB read SQL as the others do: {@code "name"} is a name, a backslash in a string is only a
     * backslash (or a value written into a schema statement could end the string early), {@code ||} joins text, and a value that
     * does not fit is refused, not cut.
     */
    static final String MYSQL_MODE = "set session sql_mode = concat(@@sql_mode, ',ANSI_QUOTES,NO_BACKSLASH_ESCAPES,PIPES_AS_CONCAT,STRICT_TRANS_TABLES')";

    /** From the pool that {@link Tx#pool} or {@link Db#on} names here, if this database has it. */
    @Override public Connection getConnection() throws SQLException { return connection(NAME.isBound() ? NAME.get() : null); }

    Connection connection(String name) throws SQLException {
        Pool own = name == null ? null : named.get(name);
        return (own == null ? this : own).take();
    }

    private Connection take() throws SQLException {
        if (closed) throw new SQLException("the pool is closed");
        try {
            if (!free.tryAcquire(wait, TimeUnit.NANOSECONDS)) {
                timeouts.increment();
                StringBuilder holders = new StringBuilder();
                long now = System.nanoTime();
                for (PooledConnection c : borrowed) {
                    holders.append(' ').append(c.thread).append(" for ").append((now - c.since) / 1_000_000).append(" ms;");
                }
                LOG.log(System.Logger.Level.WARNING, "no free database connection (" + setting + "). In use by:" + holders);
                throw new SQLTransientConnectionException("no free database connection within " + wait / 1_000_000 + " ms (" + setting + ")");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("interrupted while waiting for a database connection", e);
        }
        boolean handed = false;
        try {
            Physical physical = usable();
            var connection = new PooledConnection(this, physical);
            borrowed.add(connection);
            handed = true;
            return connection;
        } finally {
            if (!handed) free.release();
        }
    }

    private Physical usable() throws SQLException {
        long now = System.nanoTime();
        for (Physical p = idle.pollFirst(); p != null; p = idle.pollFirst()) {
            if (now - p.opened < lifetime && (now - p.returned < CHECK_AFTER || p.connection.isValid(2))) return p;
            discard(p.connection);
        }
        Connection opened = connect();
        return new Physical(opened, System.nanoTime(), System.nanoTime());
    }

    private Connection connect() throws SQLException {
        Connection opened = driver.connect(url, properties);
        if (opened == null) throw new SQLException("the driver does not take " + kind());
        if (sqlite()) {
            try (Statement s = opened.createStatement()) {
                s.execute("pragma foreign_keys = on");      // off unless asked for
                s.execute("pragma busy_timeout = 5000");
            } catch (SQLException e) {
                discard(opened);
                throw e;
            }
        }
        if (mysql()) {
            try (Statement s = opened.createStatement()) {
                s.execute(MYSQL_MODE);
                opened.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);     // as on PostgreSQL
            } catch (SQLException e) {
                discard(opened);
                throw e;
            }
        }
        return opened;
    }

    /** On PostgreSQL, on a connection beside those of the pool. */
    @Override public boolean listen(String channel, Runnable ready, Consumer<String> heard) throws SQLException {
        if (!url.startsWith("jdbc:postgresql:")) return false;
        Connection own = connect();
        try {
            PostgresSignals.listen(own, channel, ready, heard);
        } finally {
            discard(own);
        }
        return true;
    }

    @Override public void signal(String channel, String text) throws SQLException {
        try (Connection connection = getConnection(); PreparedStatement statement = connection.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, channel);
            statement.setString(2, text);
            statement.execute();
        }
    }

    void giveBack(PooledConnection lent, List<Statement> statements) {
        if (!borrowed.remove(lent)) return;
        Physical p = lent.physical;
        try {
            for (Statement s : statements) s.close();
            Connection c = p.connection;
            if (!c.getAutoCommit()) {
                c.rollback();
                c.setAutoCommit(true);
            }
            if (lent.readOnlyChanged) c.setReadOnly(false);
            if (lent.isolation != null) c.setTransactionIsolation(lent.isolation);
            c.clearWarnings();
            if (lent.altered) {
                discard(c);
                return;
            }
            Physical back = new Physical(c, p.opened, System.nanoTime());
            if (c.isClosed()) return;
            idle.addFirst(back);
            if (closed && idle.remove(back)) discard(c);       // the pool may have closed just now
        } catch (SQLException e) {
            discard(p.connection);      // in a state nobody knows
        } finally {
            free.release();
        }
    }

    private static void discard(Connection c) {
        try {
            c.close();
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, "closing a database connection failed", e);
        }
    }

    /** For the generated wiring: which of {@link Databases} this is. */
    public void database(String name) { database = name; }

    @Override public String name() { return database.equals("main") ? "database" : "database-" + database; }

    /**
     * Whether the database answers. With every connection in use it asks on a new one: a busy application is not a sick one,
     * but a database that hangs has all connections in use too.
     */
    @Override public void check() throws SQLException {
        if (!free.tryAcquire()) {
            Connection own = connect();
            try {
                answers(own);
            } finally {
                discard(own);
            }
            return;
        }
        Physical physical = null;
        boolean well = false;
        try {
            physical = usable();
            answers(physical.connection);
            well = true;
        } finally {
            if (well && !closed) idle.addFirst(new Physical(physical.connection, physical.opened, System.nanoTime()));
            else if (physical != null) discard(physical.connection);
            free.release();
        }
    }

    private static void answers(Connection connection) throws SQLException {
        if (!connection.isValid(5)) throw new SQLException("the database does not answer");
    }

    @Override public void measure(Metrics metrics) {
        metrics.describe("db_pool_waiting", "callers waiting for a connection");
        metrics.describe("db_pool_timeouts_total", "callers that waited and got none");
        measure(metrics, "main");
        named.forEach((name, pool) -> {
            pool.database = database;
            pool.measure(metrics, name);
        });
    }

    private void measure(Metrics metrics, String name) {
        metrics.gauge("db_pool_size", () -> size, "database", database, "pool", name);
        metrics.gauge("db_pool_in_use", borrowed::size, "database", database, "pool", name);
        metrics.gauge("db_pool_waiting", free::getQueueLength, "database", database, "pool", name);
        metrics.counter("db_pool_timeouts", timeouts::sum, "database", database, "pool", name);
    }

    /** How many connections are lent out now, those of the named pools included. */
    public int inUse() { return borrowed.size() + named.values().stream().mapToInt(Pool::inUse).sum(); }

    /** The same for one of {@code db.pools}. */
    public int inUse(String pool) {
        known(pool);
        return named.get(pool).inUse();
    }

    @PreDispose @Override public void close() {
        closed = true;
        List<Physical> all = new ArrayList<>(idle);
        idle.clear();
        all.forEach(p -> discard(p.connection));
        named.values().forEach(Pool::close);
    }

    @Override public Connection getConnection(String user, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("the pool has one user: db.user");
    }

    @Override public PrintWriter getLogWriter() { return null; }
    @Override public void setLogWriter(PrintWriter out) { }
    @Override public void setLoginTimeout(int seconds) { }
    @Override public int getLoginTimeout() { return (int) TimeUnit.NANOSECONDS.toSeconds(wait); }
    @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }

    @Override public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) return type.cast(this);
        throw new SQLException("not a " + type.getName());
    }

    @Override public boolean isWrapperFor(Class<?> type) { return type.isInstance(this); }
}
