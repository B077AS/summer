package io.github.b077as.summer.http;

import java.net.SocketAddress;

/**
 * Observability hook with zero dependencies: metrics, access logs and tracing modules implement this. Every method has an empty
 * default, calls happen on engine threads, and an exception thrown by a listener is logged and swallowed (it can never break a request).
 * Keep implementations fast and non-blocking.
 */
public interface ServerListener {
    default void connectionOpened(SocketAddress remote) { }
    default void connectionClosed(SocketAddress remote) { }
    /** A request was handled and its response fully written (or the write failed: {@code status} is still what was attempted). */
    default void requestCompleted(Request request, int status, long durationNanos) { }
    /** A request was refused by the parser or a limit (malformed, too large, unsupported). {@code remote} may be null. */
    default void requestRejected(SocketAddress remote, int status, String reason) { }
    /** A connection was cut off for being too slow (header, body or write timeout). */
    default void timedOut(SocketAddress remote, String phase) { }
}
