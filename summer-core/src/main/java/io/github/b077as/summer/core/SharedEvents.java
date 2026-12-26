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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Events between the servers of one application, through the table {@code summer_events}. Whoever publishes only puts the event into a queue. One
 * thread writes what has gathered there, one reads what the others wrote.
 * <p>
 * An event arrives at most once. Those of one server arrive in the order it published them. No clocks are compared.
 */
final class SharedEvents implements AutoCloseable {
    static final int MAX_NAME = 250;
    static final int MAX_LENGTH = 64 * 1024;
    private static final String CHANNEL = "summer_events";
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.events");

    private static final int QUERY_SECONDS = 10;
    private static final int MAX_WAITING = 10_000;
    private static final int MAX_WAITING_CHARS = 16 * 1024 * 1024;
    private static final int WRITE_AT_ONCE = 512;
    private static final int WRITE_CHARS = 1024 * 1024;
    /** How many rows one statement takes: few sizes, so that the database knows them. */
    private static final int[] ROWS = {64, 8, 1};
    private static final int READ_AT_ONCE = 200;
    /** Ids are given out before the rows can be seen: a number that was jumped over is asked for again this long. */
    private static final long GAP_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_GAPS = 1000;
    private static final int REMEMBERED = 10_000;
    private static final long KEEP_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final long CLEAN_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** What could not be written for this long is not news any more. */
    private static final long STALE_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final long MAX_PAUSE_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** How often is asked although the database says when there is something. */
    private static final long LISTENING_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long PROBE_NANOS = TimeUnit.SECONDS.toNanos(30);

    private record Waiting(long number, String name, String text) { }

    private record Row(long id, String sender, long number, String name, String text) { }

    private record Sent(String sender, long number) { }

    /** Everything up to this id was there at this time. */
    private record Mark(long at, long id) { }

    private final DataSource source;
    private final long poll;
    private final long keep;
    private final long clean;
    private final long stale;
    private final String self = UUID.randomUUID().toString().replace("-", "");
    /** Null if the database cannot tell when there is something. */
    private final Signals signals;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition written = lock.newCondition();
    private final ArrayDeque<Waiting> queue = new ArrayDeque<>();
    private long queued;
    private long number;
    private long warned;
    private boolean closing;
    private Thread writer;

    private final Condition wake = lock.newCondition();
    private boolean woken;
    private volatile boolean reading = true;
    private volatile Thread reader;
    private volatile Thread listener;
    /** When the last signal came, or 0: a pooler between us and the database can swallow them without a word. */
    private volatile long heard;
    private long probed;

    // only the reader's
    private long last;
    private final TreeMap<Long, Long> gaps = new TreeMap<>();
    private final Map<Sent, Boolean> seen = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Sent, Boolean> eldest) { return size() > REMEMBERED; }
    };
    private final ArrayDeque<Mark> marks = new ArrayDeque<>();
    private long cleanAt;

    private final LongAdder sent = new LongAdder();
    private final LongAdder received = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    SharedEvents(DataSource source, Duration poll, boolean create) { this(source, poll, create, KEEP_NANOS, CLEAN_NANOS, STALE_NANOS); }

    /** With times that a test can wait for. */
    SharedEvents(DataSource source, Duration poll, boolean create, long keep, long clean, long stale) {
        this.source = source;
        this.poll = poll.toNanos();
        this.keep = keep;
        this.clean = clean;
        this.stale = stale;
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

    static SharedEvents of(DataSource source, Duration poll, boolean create) {
        SharedEvents events = new SharedEvents(source, poll, create);
        LOG.log(System.Logger.Level.INFO, "events: shared with the other servers through the database");
        return events;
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

    /** @return {@code text}, or an error for whoever publishes it */
    static String checked(String name, String text) {
        if (text.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("the shared event " + name + " has " + text.length() + " characters, and may have " + MAX_LENGTH
                    + ": share the id of what it is about, not all of it");
        }
        return text;
    }

    /** Never waits for the database. */
    void send(String name, String text) {
        lock.lock();
        try {
            if (closing || queue.size() >= MAX_WAITING || queued + text.length() > MAX_WAITING_CHARS) {
                dropped.increment();
                long now = System.nanoTime();
                if (!closing && (warned == 0 || now - warned > CLEAN_NANOS)) {
                    warned = now;
                    LOG.log(System.Logger.Level.WARNING, "events: " + queue.size() + " shared events wait for the database, which does not keep up or does not answer: "
                            + "other servers miss the next ones");
                }
                return;
            }
            queue.add(new Waiting(++number, name, storable(text)));
            queued += text.length();
            written.signal();
        } finally {
            lock.unlock();
        }
    }

    /** Without what is not a character (half of a pair, NUL): some databases refuse it, and all that is written with it. */
    private static String storable(String text) {
        StringBuilder out = null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean bad = c == 0;
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) i++;
            else if (Character.isSurrogate(c)) bad = true;
            if (!bad) continue;
            if (out == null) out = new StringBuilder(text);
            out.setCharAt(i, '?');
        }
        return out == null ? text : out.toString();
    }

    private void write() {
        List<Waiting> batch = new ArrayList<>();
        long since = 0;
        int failures = 0;
        while (true) {
            if (batch.isEmpty()) {
                if (!next(batch)) return;
                since = System.nanoTime();
            }
            try {
                insert(batch);
                sent.add(batch.size());
                batch.clear();
                if (failures > 0) LOG.log(System.Logger.Level.INFO, "events: the database takes shared events again");
                failures = 0;
            } catch (Throwable e) {     // an Error too: nobody else would write the next ones
                if (failures++ == 0) LOG.log(System.Logger.Level.WARNING, "events: shared events could not be written, trying again", e);
                boolean last = closing();
                if (last || System.nanoTime() - since > stale) {
                    int lost = batch.size() + (last ? waiting() : 0);
                    dropped.add(lost);
                    LOG.log(System.Logger.Level.WARNING, "events: " + lost + " shared events did not reach the other servers");
                    batch.clear();
                    if (last) return;
                } else {
                    pause(failures);
                }
                continue;
            }
            tell();
        }
    }

    private int waiting() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    private boolean closing() {
        lock.lock();
        try {
            return closing;
        } finally {
            lock.unlock();
        }
    }

    private void pause(int failures) {
        lock.lock();
        try {
            if (!closing) written.awaitNanos(Math.min(MAX_PAUSE_NANOS, TimeUnit.MILLISECONDS.toNanos(100L << Math.min(failures, 10))));
        } catch (InterruptedException e) {
            // only close() ends it
        } finally {
            lock.unlock();
        }
    }

    /** Waits for the next ones and takes them. False when it is over. */
    private boolean next(List<Waiting> batch) {
        lock.lock();
        try {
            while (queue.isEmpty()) {
                if (closing) return false;
                try {
                    written.await();
                } catch (InterruptedException e) {
                    // only close() ends it
                }
            }
            int length = 0;
            while (!queue.isEmpty() && batch.size() < WRITE_AT_ONCE && (batch.isEmpty() || length + queue.peek().text().length() <= WRITE_CHARS)) {
                Waiting one = queue.poll();
                length += one.text().length();
                batch.add(one);
            }
            queued -= length;
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void insert(List<Waiting> batch) throws SQLException {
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

    void start(BiConsumer<String, String> receiver) {
        writer = Thread.ofVirtual().name("summer-events-write").start(this::write);
        reader = Thread.ofVirtual().name("summer-events-read").start(() -> read(receiver));
        if (signals != null) listener = Thread.ofVirtual().name("summer-events-listen").start(this::listen);
    }

    /** Whether this thread is handling an event of another server. */
    boolean receiving() { return Thread.currentThread() == reader; }

    private void read(BiConsumer<String, String> receiver) {
        int failures = 0;
        while (reading) {
            boolean more = false;
            try {
                List<Row> rows = arrived();
                if (failures > 0) LOG.log(System.Logger.Level.INFO, "events: shared events can be read again");
                failures = 0;
                for (Row row : rows) {
                    if (!reading) return;
                    if (!fresh(row)) continue;
                    received.increment();
                    receiver.accept(row.name(), row.text());
                }
                more = rows.size() >= READ_AT_ONCE;
                if (!more) {
                    if (System.nanoTime() - cleanAt > 0) clean();
                    probe();
                }
            } catch (Throwable e) {     // an Error too: nobody else would read the next ones
                if (!reading) return;
                if (failures++ == 0) LOG.log(System.Logger.Level.WARNING, "events: shared events could not be read, trying again", e);
            }
            if (!more) await(failures);
        }
    }

    private void await(int failures) {
        long pause = failures > 0 ? Math.max(poll, Math.min(MAX_PAUSE_NANOS, TimeUnit.MILLISECONDS.toNanos(100L << Math.min(failures, 10))))
                : listening() && gaps.isEmpty() ? Math.max(poll, LISTENING_NANOS) : poll;
        lock.lock();
        try {
            for (long left = pause; left > 0 && !woken && reading; ) left = wake.awaitNanos(left);
            woken = false;
        } catch (InterruptedException e) {
            // only stopReceiving() ends it
        } finally {
            lock.unlock();
        }
    }

    /** What was written since the last time, and what could not be seen then. */
    private List<Row> arrived() throws SQLException {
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

    /** Whether it is one of another server that was not here before. */
    private boolean fresh(Row row) {
        if (row.id() > last) {
            long now = System.nanoTime();
            for (long id = Math.max(last + 1, row.id() - MAX_GAPS); id < row.id(); id++) gaps.put(id, now);
            while (gaps.size() > MAX_GAPS) gaps.pollFirstEntry();
            last = row.id();
        } else {
            gaps.remove(row.id());
        }
        // written twice if the connection broke before the answer came
        return !row.sender().equals(self) && seen.putIfAbsent(new Sent(row.sender(), row.number()), true) == null;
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

    void stopReceiving() {
        reading = false;
        Thread listens = listener;
        if (listens != null) listens.interrupt();
        wake();
        Thread reads = reader;
        if (reads == null || receiving()) return;
        try {
            if (!reads.join(Duration.ofSeconds(10))) LOG.log(System.Logger.Level.WARNING, "events: a listener of a shared event is still busy");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void wake() {
        lock.lock();
        try {
            woken = true;
            wake.signal();
        } finally {
            lock.unlock();
        }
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

    // ----------------------------------------------------------------

    void measure(Metrics metrics) {
        metrics.describe("shared_events_sent_total", "events written for the other servers");
        metrics.describe("shared_events_received_total", "events of other servers handled here");
        metrics.describe("shared_events_dropped_total", "events that did not reach the other servers");
        metrics.describe("shared_events_waiting", "events not written yet");
        metrics.counter("shared_events_sent", sent::sum);
        metrics.counter("shared_events_received", received::sum);
        metrics.counter("shared_events_dropped", dropped::sum);
        metrics.gauge("shared_events_waiting", this::waiting);
    }

    /** Writes what is waiting. Called when nothing publishes any more, before the database is closed. */
    @Override public void close() {
        stopReceiving();
        lock.lock();
        try {
            closing = true;
            written.signal();
        } finally {
            lock.unlock();
        }
        if (writer == null) return;
        try {
            if (!writer.join(Duration.ofSeconds(5))) LOG.log(System.Logger.Level.WARNING, "events: the last shared events could not be written in time");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
