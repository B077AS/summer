package io.github.b077as.summer.http;

import java.util.concurrent.atomic.AtomicLong;

/**
 * What unfinished and unanswered requests may take from the heap, all connections together. Each connection has limits of its
 * own, but thousands of them, each within its limits, would still fill the heap; past this one a request is answered 503.
 */
final class RequestMemory {
    private final long limit;
    private final AtomicLong used = new AtomicLong();

    RequestMemory(long limit) { this.limit = limit; }

    long used() { return used.get(); }

    private boolean take(long bytes) {
        if (used.addAndGet(bytes) <= limit) return true;
        used.addAndGet(-bytes);
        return false;
    }

    void free(long bytes) { used.addAndGet(-bytes); }

    /** The part of one connection (or one HTTP/2 stream). Any thread. Closing it gives back what is left. */
    static final class Share {
        private final RequestMemory all;     // null: not counted
        private long held;
        private boolean closed;

        Share(RequestMemory all) { this.all = all; }

        /** An empty one with the same limit. */
        Share another() { return new Share(all); }

        synchronized long held() { return held; }

        /** False when there is no room, or the connection is gone. */
        synchronized boolean take(long bytes) {
            if (all == null) return true;
            if (closed || !all.take(bytes)) return false;
            held += bytes;
            return true;
        }

        synchronized void free(long bytes) {
            if (all == null || closed) return;
            held -= bytes;
            all.free(bytes);
        }

        /**
         * Takes bytes out of this share without giving them back: a request is being handled, and keeps its body however soon
         * the connection closes. True if the caller now has to {@link RequestMemory#free} them.
         */
        synchronized boolean handOver(long bytes) {
            if (all == null || closed) return false;
            held -= bytes;
            return true;
        }

        synchronized void close() {
            if (closed || all == null) return;
            closed = true;
            all.free(held);
            held = 0;
        }
    }
}
