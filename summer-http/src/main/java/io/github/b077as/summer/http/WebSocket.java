package io.github.b077as.summer.http;

import java.io.IOException;

/**
 * An open WebSocket (RFC 6455). Every method may be called from any thread. Sending never waits for the client: messages
 * queue, and a client that lets more than {@link ServerConfig.Builder#maxUnsentBytes} pile up is disconnected.
 */
public interface WebSocket {
    /** The request that opened the socket, with its headers, path and TLS information. */
    Request request();

    /** The subprotocol agreed on, or null. */
    String protocol();

    void send(String text) throws IOException;

    void send(byte[] binary) throws IOException;

    /** @param code 1000 for a normal close, 3000 to 4999 for the application's own */
    void close(int code, String reason);

    default void close() { close(1000, ""); }

    boolean isOpen();
}
