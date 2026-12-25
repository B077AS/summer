package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** The opening handshake (RFC 6455 section 4.2, RFC 7692 for the extension). */
final class WsUpgrade {
    private WsUpgrade() { }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    record Accepted(byte[] head, String protocol, boolean deflate) { }

    /** A request that asks to leave HTTP. Nothing that follows it on the connection is read as HTTP. */
    static boolean isRequest(Headers headers) {
        String upgrade = headers.first("upgrade");
        return upgrade != null && upgrade.equalsIgnoreCase("websocket");
    }

    /** The answer to a good request, or null with {@code refusal} filled. */
    static Accepted accept(Request request, SocketHandler handler, Response refusal) {
        Headers h = request.headers();
        String key = h.first("sec-websocket-key");
        if (request.method() != Method.GET || !request.protocol().equals("HTTP/1.1") || !isRequest(h)
                || !hasToken(h, "connection", "upgrade") || request.body().length != 0) {
            refusal.status(426).header("Upgrade", "websocket").text("This is a WebSocket endpoint");
            return null;
        }
        if (!"13".equals(h.first("sec-websocket-version"))) {
            refusal.status(426).header("Sec-WebSocket-Version", "13").header("Upgrade", "websocket").text("Version 13 only");
            return null;
        }
        if (key == null || !isKey(key)) {
            refusal.status(400).text("Bad Sec-WebSocket-Key");
            return null;
        }
        String origin = h.first("origin");
        if (origin != null && !handler.allowOrigin(origin, request)) {
            refusal.status(403).text("Origin not allowed");
            return null;
        }
        String protocol = null;
        for (String wanted : handler.protocols()) {
            if (hasToken(h, "sec-websocket-protocol", wanted)) {
                protocol = wanted;
                break;
            }
        }
        boolean deflate = handler.compression() && offersDeflate(h);
        StringBuilder head = new StringBuilder("HTTP/1.1 101 Switching Protocols\r\nupgrade: websocket\r\nconnection: Upgrade\r\n")
                .append("sec-websocket-accept: ").append(accept(key)).append("\r\n");
        if (protocol != null) head.append("sec-websocket-protocol: ").append(protocol).append("\r\n");
        if (deflate) {
            // without context takeover no connection has to keep a compressor's window between messages
            head.append("sec-websocket-extensions: permessage-deflate; server_no_context_takeover; client_no_context_takeover\r\n");
        }
        return new Accepted(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1), protocol, deflate);
    }

    static String accept(String key) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            return Base64.getEncoder().encodeToString(sha1.digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isKey(String key) {
        try {
            return key.length() == 24 && Base64.getDecoder().decode(key).length == 16;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean hasToken(Headers headers, String name, String token) {
        for (String value : headers.all(name)) {
            for (String one : value.split(",")) {
                if (one.strip().equalsIgnoreCase(token)) return true;
            }
        }
        return false;
    }

    private static boolean offersDeflate(Headers headers) {
        for (String value : headers.all("sec-websocket-extensions")) {
            offer:
            for (String offer : value.split(",")) {
                String[] parts = offer.split(";");
                if (parts.length == 0 || !parts[0].strip().equalsIgnoreCase("permessage-deflate")) continue;
                for (int i = 1; i < parts.length; i++) {
                    String name = parts[i].strip().split("=", 2)[0].strip();
                    switch (name) {
                        case "client_no_context_takeover", "server_no_context_takeover", "client_max_window_bits" -> { }
                        // the JDK cannot compress with a smaller window; an offer that insists on one is not for us
                        case "server_max_window_bits" -> {
                            if (!parts[i].replace("\"", "").strip().endsWith("=15")) continue offer;
                        }
                        default -> {
                            continue offer;
                        }
                    }
                }
                return true;
            }
        }
        return false;
    }
}
