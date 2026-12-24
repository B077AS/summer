package io.github.b077as.summer.http;

import java.util.List;

/**
 * What a WebSocket does. The calls for one socket never overlap and arrive in order, on a virtual thread that may block;
 * nothing more is read from the client while one runs. Upgrade a request with {@link Response#webSocket}.
 */
public interface SocketHandler {
    default void open(WebSocket socket) throws Exception { }

    default void message(WebSocket socket, String text) throws Exception { }

    default void message(WebSocket socket, byte[] binary) throws Exception { }

    /** The socket is gone. 1005 means the client gave no code, 1006 that the connection just broke. */
    default void closed(WebSocket socket, int code, String reason) throws Exception { }

    /** Subprotocols spoken, preferred first. The first one the client also offers is chosen. */
    default List<String> protocols() { return List.of(); }

    /** Whether to agree to {@code permessage-deflate}. Do not, where secrets and attacker chosen text share a message. */
    default boolean compression() { return false; }

    /**
     * The longest message this socket takes, 125 bytes to 256 MiB, or 0 for the server's {@code maxMessageBytes}, which it
     * may exceed. A longer one closes the socket with 1009.
     */
    default int maxMessageBytes() { return 0; }

    /**
     * Whether a browser page from this origin may connect. A browser sends the user's cookies with a WebSocket from ANY
     * site, so the default allows the server's own origin only. Clients that send no {@code Origin} are not browsers.
     */
    default boolean allowOrigin(String origin, Request request) {
        String host = request.headers().first("host");
        int at = origin.indexOf("://");
        return host != null && at > 0 && origin.substring(at + 3).equalsIgnoreCase(host);
    }
}
