package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A request body on its way to a handler that is already running. The connection puts in what arrives, the handler takes it
 * out, and what lies between them is bounded: when it is full, the connection stops reading and TCP (or the HTTP/2 window)
 * slows the client down. So a body of many gigabytes takes no more memory than a small one.
 * <p>
 * Time counts against the client only while the handler waits for it, and it has {@code bodyTimeout} for each
 * {@link #PROGRESS} bytes: a large upload may take as long as it needs, a client that drips may not.
 */
final class BodyStream extends InputStream {
    static final int PROGRESS = 64 * 1024;
    private static final int FIRST = 16 * 1024;

    /** The connection's side. Called on the reading thread, with no lock of this class held but the one between readers. */
    interface Transport {
        /** The client waits for {@code 100 Continue}: now somebody wants the body. */
        void askForBody() throws IOException;
        /** The handler took {@code n} bytes out: there is room again. */
        void taken(int n);
        /** Reads from the connection on this thread and puts it in. False if another thread does that, so waiting is enough. */
        boolean pull() throws IOException;
        /** The client was too slow. */
        void timedOut();
    }

    private final Transport transport;
    private final long max;
    private final int capacity;
    private final long timeout;
    private final RequestMemory.Share share;

    private final ReentrantLock reading = new ReentrantLock();   // one reader at a time
    private final ReentrantLock lock = new ReentrantLock();      // everything below
    private final Condition arrived = lock.newCondition();
    private byte[] first;                // what had been collected before the handler was called
    private int firstAt;
    private byte[] ring = new byte[0];
    private int at;
    private int held;
    private long received;
    private boolean expected;            // the client waits for 100 Continue
    private boolean ended;
    private boolean closed;
    private BodyException failure;
    private int progress;                // guarded by reading
    private volatile long waited;        // nanos since the last PROGRESS bytes
    private volatile long waitingSince;  // nanoTime, 0 = not waiting

    /**
     * @param first    what has arrived so far, already counted in {@code share}
     * @param capacity what may lie here at most, besides {@code first}
     */
    BodyStream(Transport transport, byte[] first, long max, int capacity, long timeout, boolean expected, RequestMemory.Share share) {
        this.transport = transport;
        this.first = first;
        this.received = first.length;
        this.max = max;
        this.capacity = capacity;
        this.timeout = timeout;
        this.expected = expected;
        this.share = share;
    }

    // ---- the connection's side

    /** False if there is no room, which a client that keeps to its window never sees. What comes after the end is dropped. */
    boolean push(byte[] b, int off, int n) throws ParseException {
        lock.lock();
        try {
            if (closed || failure != null) return true;
            expected = false;                                     // it did not wait
            if (received + n > max) throw new ParseException(413, "body too large");
            if (n > capacity - held) return false;
            if (held + n > ring.length) grow(held + n);
            int to = (at + held) % Math.max(1, ring.length);
            int straight = Math.min(n, ring.length - to);
            System.arraycopy(b, off, ring, to, straight);
            System.arraycopy(b, off + straight, ring, 0, n - straight);
            held += n;
            received += n;
            if (n > 0) arrived.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void grow(int needed) throws ParseException {
        int size = (int) Math.min(capacity, Math.max(Math.max(needed, FIRST), ring.length * 2L));
        if (!share.take(size - ring.length)) throw new ParseException(503, "too much request data in memory");
        byte[] larger;
        try {
            larger = new byte[size];
        } catch (OutOfMemoryError e) {
            share.free(size - ring.length);
            throw e;
        }
        int straight = Math.min(held, ring.length - at);
        System.arraycopy(ring, at, larger, 0, straight);
        System.arraycopy(ring, 0, larger, straight, held - straight);
        ring = larger;
        at = 0;
    }

    /** All of it has arrived. */
    void end() {
        lock.lock();
        try {
            ended = true;
            arrived.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** It will never be complete. Nothing if it is. */
    void fail(int status, String reason) {
        lock.lock();
        try {
            if (ended || closed || failure != null) return;
            failure = new BodyException(status, reason);
            drop();
            arrived.signalAll();
        } finally {
            lock.unlock();
        }
        share.close();                       // the handler may take its time to find out
    }

    boolean ended() {
        lock.lock();
        try { return ended; } finally { lock.unlock(); }
    }

    BodyException failure() {
        lock.lock();
        try { return failure; } finally { lock.unlock(); }
    }

    int held() {
        lock.lock();
        try { return held; } finally { lock.unlock(); }
    }

    /** The head of the response is about to be sent: a client that still waits to be asked will not send the body any more. */
    void responding() {
        boolean never;
        lock.lock();
        try { never = expected; } finally { lock.unlock(); }
        if (never) fail(400, "the response came before the body was asked for");
    }

    /** For a sweeper: a thread sits in {@link Transport#pull}, and the client has used up its time. */
    boolean expired(long now) {
        long since = waitingSince;
        return since != 0 && waited + (now - since) > timeout;
    }

    /** The request is over: whatever still comes is not wanted, and whoever kept the stream reads nothing more. */
    void release() {
        lock.lock();
        try {
            closed = true;
            drop();
            arrived.signalAll();
        } finally {
            lock.unlock();
        }
        share.close();
    }

    private void drop() {
        first = new byte[0];
        firstAt = 0;
        ring = new byte[0];
        at = 0;
        held = 0;
    }

    // ---- the handler's side

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
    }

    @Override public int available() {
        lock.lock();
        try { return first.length - firstAt + held; } finally { lock.unlock(); }
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        Objects.checkFromIndexSize(off, len, b.length);
        if (len == 0) return 0;
        reading.lock();
        try {
            int n;
            while ((n = take(b, off, len)) == 0) await();
            if (n < 0) return -1;
            progress += n;
            if (progress >= PROGRESS) {
                progress = 0;
                waited = 0;
            }
            return n;
        } finally {
            reading.unlock();
        }
    }

    /** 0 if there is nothing yet, -1 at the end. */
    private int take(byte[] b, int off, int len) throws IOException {
        int n;
        lock.lock();
        try {
            if (closed) throw new IOException("the request is over");
            if (failure != null) throw new BodyException(failure.status(), failure.getMessage());
            if (firstAt < first.length) {
                n = Math.min(len, first.length - firstAt);
                System.arraycopy(first, firstAt, b, off, n);
                firstAt += n;
                if (firstAt == first.length) {
                    share.free(first.length);
                    first = new byte[0];
                    firstAt = 0;
                }
                return n;
            }
            if (held == 0) return ended ? -1 : 0;
            n = Math.min(len, held);
            int straight = Math.min(n, ring.length - at);
            System.arraycopy(ring, at, b, off, straight);
            System.arraycopy(ring, 0, b, off + straight, n - straight);
            at = (at + n) % ring.length;
            held -= n;
        } finally {
            lock.unlock();
        }
        transport.taken(n);
        return n;
    }

    private void await() throws IOException {
        boolean ask;
        lock.lock();
        try {
            ask = expected;
            expected = false;
        } finally {
            lock.unlock();
        }
        if (ask) transport.askForBody();
        long since = System.nanoTime();
        waitingSince = since == 0 ? 1 : since;
        boolean slow = false;
        try {
            if (transport.pull()) return;
            lock.lock();
            try {
                while (held == 0 && !ended && !closed && failure == null && !slow) {
                    long left = timeout - waited - (System.nanoTime() - since);
                    if (left <= 0) slow = true;
                    else arrived.awaitNanos(left);
                }
            } finally {
                lock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            waitingSince = 0;
            waited += System.nanoTime() - since;
        }
        if (!slow) return;
        fail(408, "the body came too slowly: less than " + PROGRESS / 1024 + " KB in " + TimeUnit.NANOSECONDS.toMillis(timeout) + " ms");
        transport.timedOut();
    }

    /** All that is left, in memory, and counted there until the request is over. */
    byte[] readAll() throws IOException {
        BodyBuffer all = new BodyBuffer((int) Math.min(max, Integer.MAX_VALUE - 16), share);
        byte[] piece = new byte[8192];
        try {
            for (int n; (n = read(piece)) >= 0; ) all.append(piece, 0, n);
        } catch (ParseException e) {
            all.discard();
            fail(e.status, e.getMessage());
            throw new BodyException(e.status, e.getMessage());
        }
        return all.toArray();
    }

    /** For {@link Request#body}: something has been read already. */
    boolean started() {
        lock.lock();
        try { return firstAt > 0 || received > first.length + held; } finally { lock.unlock(); }
    }
}
