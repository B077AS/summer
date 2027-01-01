package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.CurrentTransaction;
import io.github.b077as.summer.core.Named;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

/**
 * Jobs in one table. A write names the version it read, so of all instances that try exactly one succeeds. Times are
 * milliseconds since 1970, by the database's clock.
 */
public class JdbcJobStore implements JobStore {
    private static final int TIMEOUT_SECONDS = 10;
    private static final int SQLITE_BUSY = 5;
    private static final int UNKNOWN_VARIABLE = 1193;
    private static final String BUSY = "scheduler: SQLite has one writer at a time, and another transaction has the file. If it is one on a "
            + "connection of your own, and this is called from it, the job waits for itself: use with(connection), before the transaction reads anything";
    private static final long CLOCK_CHECK_NANOS = 30_000_000_000L;
    private static final long CLOCK_RETRY_NANOS = 5_000_000_000L;
    private static final long CLOCK_DOUBT_MILLIS = 20;
    private static final String COLUMNS = "name, job_key, due, schedule, data, paused, requested, owner, lease_until, version, "
            + "revision, attempts, last_error, last_start, last_end, planned";

    private static final String SELECT = "SELECT " + COLUMNS + " FROM summer_jobs WHERE ";

    /** In milliseconds since 1970, whatever the session's time zone. */
    private static final String MYSQL_CLOCK = "SELECT TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', UTC_TIMESTAMP(3)) DIV 1000";
    private static final String REPLACE = "UPDATE summer_jobs SET due = ?, schedule = ?, data = ?, paused = ?, requested = ?, owner = ?, "
            + "lease_until = ?, version = version + 1, revision = ?, attempts = ?, last_error = ?, last_start = ?, last_end = ?, planned = ? "
            + "WHERE name = ? AND job_key = ? AND version = ?";

    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    /** What the application is on, and what it may be in a transaction with. */
    private final DataSource given;
    /** The same, or {@code scheduler.pool}. */
    private final DataSource source;
    /** The caller's connection, when joining its transaction; otherwise null. */
    private final Connection joined;
    /** The framework's transaction that connection is of, or null. */
    private final CurrentTransaction tx;
    /** This one on the application's own connections. */
    private final JdbcJobStore outside;
    /** Only asked, not to change anything: no locks. */
    private final boolean asking;
    private final AtomicBoolean checking = new AtomicBoolean();
    private final boolean mysql;
    /**
     * What goes before a statement of ours in a transaction of the caller's, or nothing. MariaDB since 11.6 refuses one that
     * meets a row changed since the transaction began, and rolls back all of it ({@code innodb_snapshot_isolation}); the
     * versions in our rows are the check here, so it is off for that one statement.
     */
    private final String latest;
    /** A file on this machine: its clock is ours, and it has one writer at a time instead of locks on rows. */
    private final boolean sqlite;
    /** In a transaction of the caller's: something was written that it cannot see, so read what is there now. */
    private boolean current;
    private volatile long offset;
    private volatile long checked;

    public JdbcJobStore(DataSource source, boolean create,
                        String pool) {
        this.given = source;
        this.source = pool.isBlank() ? source : own(source, pool.strip());
        this.joined = null;
        this.tx = null;
        this.asking = false;
        String product = with(connection -> connection.getMetaData().getDatabaseProductName() + " " + connection.getMetaData().getDatabaseProductVersion());
        boolean mariadb = product.toLowerCase(Locale.ROOT).contains("mariadb");   // MySQL's driver calls it MySQL, with this in the version
        this.mysql = mariadb || product.startsWith("MySQL");
        this.sqlite = product.startsWith("SQLite");
        if (!mysql && !sqlite && !product.startsWith("PostgreSQL") && !product.startsWith("H2")) {
            throw new IllegalStateException("scheduler: scheduler.store=database works with PostgreSQL, MySQL, MariaDB, SQLite and H2, not with " + product.lines().findFirst().orElse(""));
        }
        this.latest = mariadb && hasSnapshotIsolation() ? "SET STATEMENT innodb_snapshot_isolation=OFF FOR " : "";
        if (create) {
            create("CREATE TABLE IF NOT EXISTS summer_jobs (name VARCHAR(150) NOT NULL, job_key VARCHAR(200) NOT NULL, due BIGINT, "
                    + "schedule VARCHAR(500), data " + (mysql ? "LONGTEXT" : "VARCHAR") + ", paused BOOLEAN NOT NULL, requested BOOLEAN NOT NULL, "
                    + "owner VARCHAR(80), lease_until BIGINT, version BIGINT NOT NULL, revision BIGINT NOT NULL, attempts INT NOT NULL, "
                    + "last_error VARCHAR(1000), last_start BIGINT, last_end BIGINT, planned BIGINT, PRIMARY KEY (name, job_key)"
                    // names and keys that differ in case, accent or a last space are different, as everywhere else
                    + (mysql ? ", KEY summer_jobs_due (due), KEY summer_jobs_lease (lease_until)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE="
                            + (mariadb ? "utf8mb4_nopad_bin" : "utf8mb4_0900_bin") : ")"));
            if (!mysql) {
                create("CREATE INDEX IF NOT EXISTS summer_jobs_due ON summer_jobs (due)");
                create("CREATE INDEX IF NOT EXISTS summer_jobs_lease ON summer_jobs (lease_until)");
            }
        }
        upgrade(create);
        readClock();
        this.outside = this.source == given ? this : new JdbcJobStore(this, null, null, false);
    }

    /** Older servers do not know the setting. */
    private boolean hasSnapshotIsolation() {
        return with(connection -> {
            try (PreparedStatement check = prepare(connection, "SELECT @@innodb_snapshot_isolation"); var _ = limited(check)) {
                check.executeQuery().close();
                return true;
            } catch (SQLException e) {
                if (e.getErrorCode() != UNKNOWN_VARIABLE) throw e;
                return false;
            }
        });
    }

    private String inCallers(String sql) { return joined == null ? sql : latest + sql; }

    /** For a program that does not use the container. */
    static JdbcJobStore of(DataSource source, boolean create) { return new JdbcJobStore(source, create, ""); }

    private static DataSource own(DataSource source, String pool) {
        if (source instanceof Named<?> all) {
            try {
                if (all.named(pool) instanceof DataSource own) return own;
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("scheduler.pool: " + e.getMessage(), e);
            }
        }
        throw new IllegalStateException("scheduler.pool=" + pool + " is one of db.pools, which only the DataSource of @Use(Database.class) has: this application has a "
                + source.getClass().getName());
    }

    private JdbcJobStore(JdbcJobStore from, Connection joined, CurrentTransaction tx, boolean asking) {
        this.given = from.given;
        this.source = from.given;
        this.joined = joined;
        this.tx = tx;
        this.outside = this;
        this.asking = asking;
        this.mysql = from.mysql;
        this.latest = from.latest;
        this.sqlite = from.sqlite;
        this.offset = from.offset;
        this.checked = from.checked;
    }

    @Override public JobStore on(Connection connection) { return new JdbcJobStore(this, connection, null, false); }

    @Override public JobStore here(CurrentTransaction tx, boolean writes) {
        if (tx == null) return outside;
        Connection connection = tx.with(given, Connection.class, writes ? "changing a job" : "asking for a job's state", writes);
        return connection == null ? outside : new JdbcJobStore(this, connection, tx, !writes);
    }

    @Override public Instant now() {
        // not in a transaction: that has a connection already, and would wait for a second one
        if (System.nanoTime() - checked > CLOCK_CHECK_NANOS && joined == null && CurrentTransaction.get() == null && checking.compareAndSet(false, true)) {
            try {
                readClock();
            } catch (RuntimeException e) {
                // the database is away: what we last knew is still right, and a job that ends now needs a time
                checked = System.nanoTime() - CLOCK_CHECK_NANOS + CLOCK_RETRY_NANOS;
            } finally {
                checking.set(false);
            }
        }
        return Instant.ofEpochMilli(System.currentTimeMillis() + offset);
    }

    /** How far the database's clock is from ours. Asked now and then, not on every call. */
    private void readClock() {
        if (sqlite) {
            checked = System.nanoTime();
            return;
        }
        offset = with(connection -> {
            long best = Long.MAX_VALUE;
            long difference = 0;
            // an answer that took long, because of a pause on either side, says little: ask again
            for (int i = 0; i < 3 && best > CLOCK_DOUBT_MILLIS; i++) {
                long before = System.currentTimeMillis();
                long started = System.nanoTime();
                try (PreparedStatement statement = prepare(connection, mysql ? MYSQL_CLOCK : "SELECT CURRENT_TIMESTAMP"); var _ = limited(statement); ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    long took = (System.nanoTime() - started) / 1_000_000;
                    if (took >= best) continue;
                    best = took;
                    long database = mysql ? rows.getLong(1) : rows.getObject(1, OffsetDateTime.class).toInstant().toEpochMilli();
                    difference = database - (before + took / 2);
                }
            }
            return difference;
        });
        checked = System.nanoTime();
    }

    /**
     * In a transaction of the caller's on MySQL, whose default isolation shows the rows as they were when it began, a row that
     * is there is read again as it is now: a job that has ended since must not count as waiting. On SQLite the lock is taken
     * before reading: a transaction that has read and then wants to write is refused at once if somebody else is writing.
     */
    @Override public Optional<JobRow> read(String name, String key) {
        String one = "name = ? AND job_key = ?";
        if (asking) return select(one, name, key).stream().findFirst();
        if (joined != null && sqlite) with(connection -> update(connection, "UPDATE summer_jobs SET version = version WHERE 1 = 0"));
        if (joined == null || !mysql) return select(one, name, key).stream().findFirst();
        if (!current && select(one, name, key).isEmpty()) return Optional.empty();
        return with(connection -> query(connection, inCallers(SELECT + one + " FOR UPDATE"), name, key)).stream().findFirst();
    }

    @Override public boolean insert(JobRow row) {
        return with(connection -> {
            // in a transaction of the caller's, a duplicate must not spoil it: PostgreSQL would refuse all that follows
            Savepoint before = connection.getAutoCommit() ? null : connection.setSavepoint();
            try {
                update(connection, inCallers("INSERT INTO summer_jobs (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"),
                        row.name(), row.key(), millis(row.due()), row.schedule(), row.data(), row.paused(), row.requested(), row.owner(),
                        millis(row.leaseUntil()), row.version(), row.revision(), row.attempts(), row.lastError(), millis(row.lastStart()),
                        millis(row.lastEnd()), millis(row.planned()));
                if (before != null) connection.releaseSavepoint(before);
                return true;
            } catch (SQLException e) {
                try {
                    if (before != null) connection.rollback(before);
                } catch (SQLException gone) {   // with the whole transaction: why is what counts
                    e.addSuppressed(gone);
                    throw e;
                }
                if (duplicate(e)) {
                    current = true;
                    return false;
                }
                throw e;
            }
        });
    }

    /** SQLite's driver gives no state, only words. */
    private static boolean duplicate(SQLException e) {
        return e.getSQLState() != null ? e.getSQLState().startsWith("23") : e.getMessage() != null && e.getMessage().contains("UNIQUE constraint failed");
    }

    @Override public boolean replace(JobRow row) { return write(REPLACE, values(row)); }

    private static Object[] values(JobRow row) {
        return new Object[] {millis(row.due()), row.schedule(), row.data(), row.paused(), row.requested(), row.owner(), millis(row.leaseUntil()),
                row.revision(), row.attempts(), row.lastError(), millis(row.lastStart()), millis(row.lastEnd()), millis(row.planned()),
                row.name(), row.key(), row.version()};
    }

    /**
     * One transaction. It first locks the rows that nobody else has locked, so it never waits: not for another instance that
     * claims the same rows, nor for an application's transaction that has rescheduled one of them and is still open. On SQLite it waits for whoever is
     * writing, as every write does.
     */
    @Override public boolean[] replaceAll(List<JobRow> rows) {
        if (rows.isEmpty()) return new boolean[0];
        if (joined != null) return JobStore.super.replaceAll(rows);
        return with(connection -> {
            boolean[] written = new boolean[rows.size()];
            // MySQL's default would also lock the gaps between the rows, and with them other jobs' inserts
            int isolation = connection.getTransactionIsolation();
            if (mysql) connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            connection.setAutoCommit(false);
            try {
                // SQLite: the first update takes the only lock there is
                List<Integer> ours = sqlite ? IntStream.range(0, rows.size()).boxed().toList() : lockFree(connection, rows);
                if (!ours.isEmpty()) {
                    try (PreparedStatement statement = prepare(connection, REPLACE); var _ = limited(statement)) {
                        for (int i : ours) {
                            set(statement, values(rows.get(i)));
                            statement.addBatch();
                        }
                        int[] counts = statement.executeBatch();
                        for (int i = 0; i < counts.length; i++) written[ours.get(i)] = counts[i] == 1 || counts[i] == Statement.SUCCESS_NO_INFO;   // some drivers rewrite batches
                    }
                }
                connection.commit();
            } catch (SQLException e) {
                try {
                    connection.rollback();
                } catch (SQLException broken) {
                    e.addSuppressed(broken);
                    throw e;
                }
                if (!lostRace(e)) throw e;
                written = new boolean[rows.size()];
            }
            connection.setAutoCommit(true);
            if (mysql) connection.setTransactionIsolation(isolation);
            return written;
        });
    }

    /** Locks those rows that still have the version given and that nobody has locked; returns their places in the list. */
    private static List<Integer> lockFree(Connection connection, List<JobRow> rows) throws SQLException {
        Map<List<String>, Integer> places = new HashMap<>();
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            JobRow row = rows.get(i);
            places.put(List.of(row.name(), row.key()), i);
            values.addAll(List.of(row.name(), row.key(), row.version()));
        }
        String one = "(name = ? AND job_key = ? AND version = ?)";
        String sql = "SELECT name, job_key FROM summer_jobs WHERE " + one + (" OR " + one).repeat(rows.size() - 1) + " FOR UPDATE SKIP LOCKED";
        List<Integer> out = new ArrayList<>();
        try (PreparedStatement statement = prepare(connection, sql, values.toArray()); var _ = limited(statement); ResultSet found = statement.executeQuery()) {
            while (found.next()) out.add(places.get(List.of(found.getString(1), found.getString(2))));
        }
        return out;
    }

    @Override public boolean delete(JobRow row) {
        return write("DELETE FROM summer_jobs WHERE name = ? AND job_key = ? AND version = ?", row.name(), row.key(), row.version());
    }

    /** One row or none. A database set to stricter isolation reports a lost race as an error: that is a "none" too. */
    private boolean write(String sql, Object... values) {
        return with(connection -> {
            try {
                return update(connection, inCallers(sql), values) == 1;
            } catch (SQLException e) {
                if (joined == null && lostRace(e)) return false;
                throw e;
            }
        });
    }

    private static boolean lostRace(SQLException e) { return e.getSQLState() != null && e.getSQLState().startsWith("40"); }

    @Override public List<JobRow> controls(Collection<String> names) {
        if (names.isEmpty()) return List.of();
        return select("job_key = '' AND name IN " + marks(names), names.toArray());
    }

    @Override public List<JobRow> due(Collection<String> names, Instant now, int limit) {
        return names.isEmpty() ? List.of() : with(connection -> due(connection, names, now, limit, ""));
    }

    /**
     * The statement is a transaction of its own, so the locks it takes to find out are gone when it ends. SQLite has no locks on
     * rows: whoever writes there holds up all writes.
     */
    @Override public List<JobRow> dueUnlocked(Collection<String> names, Instant now, int limit) {
        if (sqlite || joined != null || names.isEmpty()) return due(names, now, limit);
        return with(connection -> {
            int isolation = connection.getTransactionIsolation();
            if (mysql) connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);   // as in replaceAll
            List<JobRow> out = due(connection, names, now, limit, " FOR UPDATE SKIP LOCKED");
            if (mysql) connection.setTransactionIsolation(isolation);
            return out;
        });
    }

    private static List<JobRow> due(Connection connection, Collection<String> names, Instant now, int limit, String locking) throws SQLException {
        List<Object> values = new ArrayList<>(names);
        values.add(millis(now));
        values.add(millis(now));
        return select(connection, "name IN " + marks(names) + " AND due <= ? AND (owner IS NULL OR lease_until <= ?) ORDER BY due LIMIT " + limit + locking,
                values.toArray());
    }

    @Override public Optional<Instant> nextDue(Collection<String> names, Instant now) {
        if (names.isEmpty()) return Optional.empty();
        List<Object> values = new ArrayList<>();
        values.addAll(names);
        values.add(millis(now));
        values.add(millis(now));
        values.addAll(names);
        values.add(millis(now));
        // two questions that an index answers each, whatever the number of rows that wait
        String sql = "SELECT MIN(moment) FROM (SELECT MIN(due) AS moment FROM summer_jobs WHERE name IN " + marks(names)
                + " AND due > ? AND (owner IS NULL OR lease_until <= ?) UNION ALL "
                + "SELECT MIN(lease_until) AS moment FROM summer_jobs WHERE name IN " + marks(names) + " AND lease_until > ? AND due IS NOT NULL) times";
        return with(connection -> {
            try (PreparedStatement statement = prepare(connection, sql, values.toArray()); var _ = limited(statement); ResultSet rows = statement.executeQuery()) {
                rows.next();
                return Optional.ofNullable(instant(rows, 1));
            }
        });
    }

    @Override public List<JobRow> rows(String name) { return select("name = ?", name); }

    @Override public void rename(String from, String to) {
        with(connection -> update(connection, "UPDATE summer_jobs SET name = ? WHERE name = ? AND NOT EXISTS "
                // one level more than needed, for MySQL
                + "(SELECT 1 FROM (SELECT name FROM summer_jobs WHERE name = ? LIMIT 1) taken)", to, from, to));
    }

    private List<JobRow> select(String where, Object... values) { return with(connection -> select(connection, where, values)); }

    private static List<JobRow> select(Connection connection, String where, Object... values) throws SQLException {
        return query(connection, SELECT + where, values);
    }

    private static List<JobRow> query(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values);
             var _ = limited(statement); ResultSet rows = statement.executeQuery()) {
            List<JobRow> out = new ArrayList<>();
            while (rows.next()) {
                out.add(new JobRow(rows.getString(1), rows.getString(2), instant(rows, 3), rows.getString(4), rows.getString(5),
                        rows.getBoolean(6), rows.getBoolean(7), rows.getString(8), instant(rows, 9), rows.getLong(10),
                        rows.getLong(11), rows.getInt(12), rows.getString(13), instant(rows, 14), instant(rows, 15), instant(rows, 16)));
            }
            return out;
        }
    }

    private <T> T with(Work<T> work) {
        try {
            if (joined != null) return work.run(joined);
            try (Connection connection = source.getConnection()) {
                if (!connection.getAutoCommit()) connection.setAutoCommit(true);
                return work.run(connection);
            }
        } catch (SQLException e) {
            if (tx != null) tx.failed(given, e);
            if (sqlite && (e.getErrorCode() & 0xff) == SQLITE_BUSY) throw new IllegalStateException(BUSY, e);
            throw new IllegalStateException("scheduler: the database failed", e);
        }
    }

    /** Two instances starting together may both try to create. */
    private void create(String sql) {
        with(connection -> {
            try (Statement statement = connection.createStatement()) {
                statement.execute(sql);
            } catch (SQLException e) {
                try (PreparedStatement check = prepare(connection, "SELECT 1 FROM summer_jobs WHERE 1 = 0"); var _ = limited(check)) {
                    check.executeQuery().close();   // throws if it is not there
                }
            }
            return null;
        });
    }

    /** The first versions had no {@code planned}. */
    private void upgrade(boolean allowed) {
        with(connection -> {
            if (hasPlanned(connection)) return null;
            String add = "ALTER TABLE summer_jobs ADD COLUMN planned BIGINT";
            if (!allowed) throw new IllegalStateException("scheduler: the table summer_jobs is missing, not readable, or older than this version, which needs: " + add);
            try (Statement statement = connection.createStatement()) {
                statement.execute(add);
            } catch (SQLException e) {
                if (!hasPlanned(connection)) throw e;   // or else another instance was quicker
            }
            return null;
        });
    }

    private static boolean hasPlanned(Connection connection) {
        try (PreparedStatement check = prepare(connection, "SELECT planned FROM summer_jobs WHERE 1 = 0"); var _ = limited(check)) {
            check.executeQuery().close();
            return true;
        } catch (SQLException e) {
            return false;
        }
    }

    private static int update(Connection connection, String sql, Object... values) throws SQLException {
        try (PreparedStatement statement = prepare(connection, sql, values); var _ = limited(statement)) {
            return statement.executeUpdate();
        }
    }

    private interface Limited extends AutoCloseable {
        @Override void close() throws SQLException;
    }

    /** Until closed: H2 has one limit for the whole connection, and the application's queries come after ours on it. */
    private static Limited limited(Statement statement) throws SQLException {
        int before = statement.getQueryTimeout();
        statement.setQueryTimeout(TIMEOUT_SECONDS);
        return () -> statement.setQueryTimeout(before);
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... values) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        set(statement, values);
        return statement;
    }

    private static void set(PreparedStatement statement, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
    }

    private static String marks(Collection<String> names) { return "(?" + ", ?".repeat(names.size() - 1) + ")"; }

    private static Long millis(Instant at) { return at == null ? null : at.toEpochMilli(); }

    private static Instant instant(ResultSet rows, int column) throws SQLException {
        long millis = rows.getLong(column);
        return rows.wasNull() ? null : Instant.ofEpochMilli(millis);
    }
}
