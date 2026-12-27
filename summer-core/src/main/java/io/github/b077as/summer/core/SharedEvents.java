package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

/**
 * Events between the servers of one application, through what they share. Whoever publishes only puts the event into a queue. One
 * thread writes what has gathered there, one reads what the others wrote.
 * <p>
 * An event arrives at most once. Those of one server arrive in the order it published them. No clocks are compared.
 */
abstract class SharedEvents implements AutoCloseable {
    static final int MAX_NAME = 250;
    static final int MAX_LENGTH = 64 * 1024;
    static final System.Logger LOG = System.getLogger("io.github.b077as.summer.events");

    private static final int MAX_WAITING = 10_000;
    private static final int MAX_WAITING_CHARS = 16 * 1024 * 1024;
    private static final int WRITE_AT_ONCE = 512;
    private static final int WRITE_CHARS = 1024 * 1024;
    static final int READ_AT_ONCE = 200;
    private static final int REMEMBERED = 10_000;
    /** How long an event stays for servers that are slow or away. */
    static final long KEEP_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final long WARN_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** What could not be written for this long is not news any more. */
    static final long STALE_NANOS = TimeUnit.MINUTES.toNanos(1);
    static final long MAX_PAUSE_NANOS = TimeUnit.SECONDS.toNanos(5);

    record Waiting(long number, String name, String text) { }

    record Row(long id, String sender, long number, String name, String text) { }

    private record Sent(String sender, long number) { }

    /** What it goes through, in a message. */
    private final String through;
    private final long stale;
    final String self = UUID.randomUUID().toString().replace("-", "");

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
    volatile boolean reading = true;
    private volatile Thread reader;

    /** Only the reader's. */
    private final Map<Sent, Boolean> seen = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Sent, Boolean> eldest) { return size() > REMEMBERED; }
    };

    private final LongAdder sent = new LongAdder();
    private final LongAdder received = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    SharedEvents(String through, long stale) {
        this.through = through;
        this.stale = stale;
    }

    // ---------------------------------------------------------------- how

    /** Writes them all, in their order. If it fails it is called again with the same. */
    abstract void write(List<Waiting> batch) throws Exception;

    /** What was written since the last time; it may wait for it. */
    abstract List<Row> arrived() throws Exception;

    /** That one is taken care of. */
    abstract void passed(Row row);

    /** Called by the reader when there is no more for now. */
    abstract void quiet() throws Exception;

    /** How long the reader then waits, if nobody wakes it. */
    abstract long pause();

    /** The reader is about to start. */
    abstract void begin();

    /** It is to stop, and may be waiting in {@link #arrived}. */
    abstract void end();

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
                if (!closing && (warned == 0 || now - warned > WARN_NANOS)) {
                    warned = now;
                    LOG.log(System.Logger.Level.WARNING, "events: " + queue.size() + " shared events wait for " + through + ", which does not keep up or does not answer: "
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
                write(batch);
                sent.add(batch.size());
                batch.clear();
                if (failures > 0) LOG.log(System.Logger.Level.INFO, "events: " + through + " takes shared events again");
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
            }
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

    // ---------------------------------------------------------------- receiving

    void start(BiConsumer<String, String> receiver) {
        LOG.log(System.Logger.Level.INFO, "events: shared with the other servers through " + through);
        writer = Thread.ofVirtual().name("summer-events-write").start(this::write);
        reader = Thread.ofVirtual().name("summer-events-read").start(() -> read(receiver));
        begin();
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
                if (!more) quiet();
            } catch (Throwable e) {     // an Error too: nobody else would read the next ones
                if (!reading) return;
                if (failures++ == 0) LOG.log(System.Logger.Level.WARNING, "events: shared events could not be read, trying again", e);
            }
            if (!more) await(failures);
        }
    }

    private void await(int failures) {
        long pause = failures > 0 ? Math.max(pause(), Math.min(MAX_PAUSE_NANOS, TimeUnit.MILLISECONDS.toNanos(100L << Math.min(failures, 10)))) : pause();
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

    /** Whether it is one of another server that was not here before: it is written twice if the connection broke before the answer came. */
    private boolean fresh(Row row) {
        passed(row);
        return !row.sender().equals(self) && seen.putIfAbsent(new Sent(row.sender(), row.number()), true) == null;
    }

    void stopReceiving() {
        reading = false;
        end();
        wake();
        Thread reads = reader;
        if (reads == null || receiving()) return;
        try {
            if (!reads.join(Duration.ofSeconds(10))) LOG.log(System.Logger.Level.WARNING, "events: a listener of a shared event is still busy");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    final void wake() {
        lock.lock();
        try {
            woken = true;
            wake.signal();
        } finally {
            lock.unlock();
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

    /** Writes what is waiting. Called when nothing publishes any more, before what it goes through is closed. */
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
