package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;

/**
 * The response a handler builds. It is buffered and written by the engine when the handler returns, so the engine can set
 * {@code Content-Length}, {@code Date} and {@code Connection} correctly and always. (Streaming and chunked responses are a
 * later slice.) Header names and values are validated: CR, LF and other control characters are rejected, which closes the
 * response-splitting door for every module built on top.
 */
public final class Response {
    private static final byte[] EMPTY = new byte[0];

    public Response() { }

    private int status = 200;
    private final Headers headers = new Headers();
    private byte[] body = EMPTY;

    public int status() { return status; }

    public Response status(Status status) { return status(status.code()); }

    public Response status(int status) {
        if (status < 200 || status > 599) throw new IllegalArgumentException("status must be 200..599 (1xx is engine-managed): " + status);
        this.status = status;
        return this;
    }

    public Headers headers() { return headers; }

    /** Appends a header field. {@code Content-Length}, {@code Transfer-Encoding} and {@code Connection} are managed by the engine. */
    public Response header(String name, String value) {
        validate(name, value);
        headers.add(name, value);
        return this;
    }

    public Response setHeader(String name, String value) {
        validate(name, value);
        headers.set(name, value);
        return this;
    }

    public Response contentType(String value) { return setHeader("Content-Type", value); }

    public Response body(byte[] body) { this.body = body == null ? EMPTY : body; return this; }

    public Response body(String text) { return body(text.getBytes(StandardCharsets.UTF_8)); }

    /** Convenience: {@code text/plain; charset=utf-8} body. */
    public Response text(String text) { contentType("text/plain; charset=utf-8"); return body(text); }

    public byte[] body() { return body; }

    static void validate(String name, String value) {
        if (name == null || name.isEmpty()) throw new IllegalArgumentException("empty header name");
        for (int i = 0; i < name.length(); i++) {
            if (!HeaderChars.isTokenChar(name.charAt(i))) throw new IllegalArgumentException("illegal character in header name: " + name);
        }
        switch (name.toLowerCase(java.util.Locale.ROOT)) {
            case "content-length", "transfer-encoding", "connection" ->
                    throw new IllegalArgumentException("header is managed by the engine: " + name);
            default -> { }
        }
        if (value == null) throw new IllegalArgumentException("null header value for " + name);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\t') continue;
            if (c < 0x20 || c == 0x7F || c > 0xFF) throw new IllegalArgumentException("illegal character in header value for " + name);
        }
    }
}
