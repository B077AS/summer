package io.github.b077as.summer.core;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** {@code events.store=database}: through the table {@code summer_events}. */
final class DatabaseEvents extends SharedEvents {
    private static final String CHANNEL = "summer_events";
    private static final int QUERY_SECONDS = 10;
    /** How many rows one statement takes: few sizes, so that the database knows them. */
    private static final int[] ROWS = {64, 8, 1};
    /** Ids are given out before the rows can be seen: a number that was jumped over is asked for again this long. */
    private static final long GAP_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_GAPS = 1000;
    private static final long CLEAN_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** How often is asked although the database says when there is something. */
    private static final long LISTENING_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long PROBE_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** Everything up to this id was there at this time. */
    private record Mark(long at, long id) { }

    private final DataSource source;
    private final long poll;
    private final long keep;
    private final long clean;
    /** Null if the database cannot tell when there is something. */
    private final Signals signals;
    private volatile Thread listener;
    /** When the last signal came, or 0: a pooler between us and the database can swallow them without a word. */
    private volatile long heard;
    private long probed;

    // only the reader's
    private long last;
    private final TreeMap<Long, Long> gaps = new TreeMap<>();
    private final ArrayDeque<Mark> marks = new ArrayDeque<>();
    private long cleanAt;

    DatabaseEvents(DataSource source, Duration poll, boolean create) { this(source, poll, create, KEEP_NANOS, CLEAN_NANOS, STALE_NANOS); }

    /** With times that a test can wait for. */
    DatabaseEvents(DataSource source, Duration poll, boolean create, long keep, long clean, long stale) {
        super("the database", stale);
        this.source = source;
        this.poll = poll.toNanos();
        this.keep = keep;
        this.clean = clean;
        try (Connection connection = connection()) {
            String product = (connection.getMetaData().getDatabaseProductName() + " " + connection.getMetaData().getDatabaseProductVersion()).toLowerCase(Locale.ROOT);
            if (create) create(connection, product);
            this.last = newest(connection);
            this.signals = product.startsWith("postgresql") && source instanceof Signals s ? s : null;
        } catch (SQLException e) {
            throw new IllegalStateException("events: events.store=database, and the database failed", e);
        }
        long now = System.nanoTime();
        marks.add(new Mark(now, last));     // what servers that are gone have left is cleaned up too
        cleanAt = now + ThreadLocalRandom.current().nextLong(clean / 2, clean);
    }

    // ---------------------------------------------------------------- the table

    private Connection connection() throws SQLException {
        Connection connection = source.getConnection();
        if (!connection.getAutoCommit()) connection.setAutoCommit(true);
        return connection;
    }

    private static void create(Connection connection, String product) throws SQLException {
        String id;
        String text = "TEXT NOT NULL";
        String options = "";
        if (product.contains("mariadb") || product.startsWith("mysql")) {   // MySQL's driver calls MariaDB MySQL, and has the truth in the version
            id = "BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY";
            text = "MEDIUMTEXT NOT NULL";
            options = " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=" + (product.contains("mariadb") ? "utf8mb4_nopad_bin" : "utf8mb4_0900_bin");
        } else if (product.startsWith("postgresql")) {
            id = "BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY";
        } else if (product.startsWith("h2")) {
            id = "BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY";
            text = "VARCHAR NOT NULL";
        } else if (product.startsWith("sqlite")) {
            id = "INTEGER PRIMARY KEY AUTOINCREMENT";       // without that word, an id comes again once its row is deleted
        } else {
            throw new IllegalStateException("events: events.store=database works with PostgreSQL, MySQL, MariaDB, SQLite and H2, not with " + product.lines().findFirst().orElse(""));
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS summer_events (id " + id + ", sender VARCHAR(40) NOT NULL, number BIGINT NOT NULL, name VARCHAR("
                    + MAX_NAME + ") NOT NULL, data " + text + ")" + options);
        } catch (SQLException e) {      // two servers that start together may both try
            newest(connection);         // throws if it is not there
        }
    }

    private static long newest(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); var _ = limited(statement); ResultSet rows = statement.executeQuery("SELECT MAX(id) FROM summer_events")) {
            rows.next();
            return rows.getLong(1);     // 0 if there is none
        }
    }

    private interface Limited extends AutoCloseable {
        @Override void close() throws SQLException;
    }

    /** Until closed: H2 has one limit for the whole connection, which goes back to a pool. */
    private static Limited limited(Statement statement) throws SQLException {
        int before = statement.getQueryTimeout();
        statement.setQueryTimeout(QUERY_SECONDS);
        return () -> statement.setQueryTimeout(before);
    }

    // ---------------------------------------------------------------- sending

    @Override void write(List<Waiting> batch) throws SQLException {
        try (Connection connection = connection()) {
            boolean one = Arrays.stream(ROWS).anyMatch(size -> size == batch.size());
            if (!one) connection.setAutoCommit(false);
            boolean done = false;
            try {
                int at = 0;
                for (int size : ROWS) {
                    if (batch.size() - at < size) continue;
                    String values = String.join(", ", Collections.nCopies(size, "(?, ?, ?, ?)"));
                    try (PreparedStatement statement = connection.prepareStatement("INSERT INTO summer_events (sender, number, name, data) VALUES " + values);
                         var _ = limited(statement)) {
                        for (; batch.size() - at >= size; at += size) {
                            for (int i = 0; i < size; i++) {
                                Waiting event = batch.get(at + i);
                                statement.setString(4 * i + 1, self);
                                statement.setLong(4 * i + 2, event.number());
                                statement.setString(4 * i + 3, event.name());
                                statement.setString(4 * i + 4, event.text());
                            }
                            statement.executeUpdate();
                        }
                    }
                }
                if (!one) connection.commit();
                done = true;
            } finally {
                if (!one) {
                    try {
                        if (!done) connection.rollback();
                        connection.setAutoCommit(true);
                    } catch (SQLException e) {
                        LOG.log(System.Logger.Level.DEBUG, "events: ending a transaction failed", e);      // a pool throws such a connection away
                    }
                }
            }
        }
        tell();
    }

    private void tell() {
        if (signals == null) return;
        try {
            signals.signal(CHANNEL, self);
        } catch (Exception e) {
            LOG.log(System.Logger.Level.DEBUG, "events: telling the other servers failed: they look by themselves", e);
        }
    }

    // ---------------------------------------------------------------- receiving

    @Override void begin() {
        if (signals != null) listener = Thread.ofVirtual().name("summer-events-listen").start(this::listen);
    }

    @Override void end() {
        Thread listens = listener;
        if (listens != null) listens.interrupt();
    }

    @Override long pause() { return listening() && gaps.isEmpty() ? Math.max(poll, LISTENING_NANOS) : poll; }

    @Override void quiet() throws SQLException {
        if (System.nanoTime() - cleanAt > 0) clean();
        probe();
    }

    /** What was written since the last time, and what could not be seen then. */
    @Override List<Row> arrived() throws SQLException {
        long now = System.nanoTime();
        gaps.values().removeIf(since -> now - since > GAP_NANOS);
        String missed = "";
        if (!gaps.isEmpty()) {
            StringJoiner ids = new StringJoiner(", ", " OR id IN (", ")");
            for (Long id : gaps.keySet()) ids.add(id.toString());
            missed = ids.toString();
        }
        List<Row> out = new ArrayList<>();
        // one statement: it sees the events of a server as they were written, never a later one without the one before
        try (Connection connection = connection();
             PreparedStatement statement = connection.prepareStatement("SELECT id, sender, number, name, CASE WHEN sender = ? THEN NULL ELSE data END FROM summer_events "
                     + "WHERE id > ?" + missed + " ORDER BY id LIMIT " + READ_AT_ONCE);
             var _ = limited(statement)) {
            statement.setString(1, self);
            statement.setLong(2, last);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) out.add(new Row(rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getString(4), rows.getString(5)));
            }
        }
        return out;
    }

    @Override void passed(Row row) {
        if (row.id() > last) {
            long now = System.nanoTime();
            for (long id = Math.max(last + 1, row.id() - MAX_GAPS); id < row.id(); id++) gaps.put(id, now);
            while (gaps.size() > MAX_GAPS) gaps.pollFirstEntry();
            last = row.id();
        } else {
            gaps.remove(row.id());
        }
    }

    /** Deletes what every server that runs has had minutes to read. */
    private void clean() throws SQLException {
        long now = System.nanoTime();
        cleanAt = now + clean;
        try (Connection connection = connection()) {
            Mark old = null;
            while (!marks.isEmpty() && now - marks.peek().at() > keep) old = marks.poll();
            if (old != null) {
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM summer_events WHERE id <= ?"); var _ = limited(statement)) {
                    statement.setLong(1, old.id());
                    statement.executeUpdate();
                }
            }
            long newest = newest(connection);
            if (newest > 0 && newest < last) {
                LOG.log(System.Logger.Level.WARNING, "events: summer_events was emptied or replaced: going on from what is there now");
                last = newest;
                gaps.clear();
                marks.clear();
            }
        }
        marks.add(new Mark(now, last));
    }

    // ---------------------------------------------------------------- being told

    private boolean listening() {
        long at = heard;
        return at != 0 && System.nanoTime() - at < 2 * PROBE_NANOS + LISTENING_NANOS;
    }

    /** Sends a signal now and then that has to come back here. As long as it does, asking the database seldom is enough. */
    private void probe() {
        if (signals == null || listener == null) return;
        long now = System.nanoTime();
        if (probed != 0 && now - probed < PROBE_NANOS) return;
        probed = now;
        tell();
    }

    private void listen() {
        boolean told = false;
        while (reading) {
            try {
                if (!signals.listen(CHANNEL, this::tell, from -> {
                    heard = System.nanoTime();
                    if (!from.equals(self)) wake();
                })) return;
            } catch (Throwable e) {
                heard = 0;
                if (!reading) return;
                LOG.log(told ? System.Logger.Level.DEBUG : System.Logger.Level.INFO, "events: the database cannot say when there are shared events: they are looked for instead ("
                        + e.getMessage() + ")");
                told = true;
            }
            heard = 0;
            try {
                Thread.sleep(MAX_PAUSE_NANOS / 1_000_000);
            } catch (InterruptedException e) {
                // stopReceiving() has set reading
            }
        }
    }
}
