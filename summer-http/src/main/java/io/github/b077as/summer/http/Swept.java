package io.github.b077as.summer.http;

/** A connection with its own thread, watched by the server's sweeper for absolute deadlines. */
interface Swept {
    /** Sweeper thread: must not block. */
    void sweep(long now);

    /** Any thread: cut the connection now. */
    void abort();

    static Swept of(Protocol.Session session) {
        return new Swept() {
            @Override public void sweep(long now) { session.sweep(now); }
            @Override public void abort() { session.abort(); }
        };
    }
}
