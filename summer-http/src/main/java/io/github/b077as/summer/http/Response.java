package io.github.b077as.summer.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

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
    private final Headers headers = new Headers(true);
    private byte[] body = EMPTY;
    private BodyWriter streamWriter;
    private boolean endless;                                 // an event stream: only shutdown or the client ends it
    private long streamLength = -1;
    private Path file;
    private long fileLength;
    private SocketHandler socket;

    public int status() { return status; }

    public Response status(Status status) { return status(status.code()); }

    public Response status(int status) {
        if (status < 200 || status > 599) throw new IllegalArgumentException("status must be 200..599 (1xx is engine-managed): " + status);
        this.status = status;
        this.socket = null;                                  // whoever sets a status after webSocket(...) wants that instead
        return this;
    }

    public Headers headers() { return headers; }

    /** Appends a header field. {@code Content-Length}, {@code Transfer-Encoding} and {@code Connection} are managed by the engine. */
    public Response header(String name, String value) {
        headers.add(name, value);
        return this;
    }

    public Response setHeader(String name, String value) {
        headers.set(name, value);
        return this;
    }

    public Response contentType(String value) { return setHeader("Content-Type", value); }

    public Response body(byte[] body) { this.body = body == null ? EMPTY : body; streamWriter = null; file = null; socket = null; return this; }

    /**
     * Streams the body with {@code Transfer-Encoding: chunked} (HTTP/1.1) or until the connection closes (HTTP/1.0).
     * The writer runs after the handler returns; it may block and may call {@code flush()}. If it throws, the connection is closed
     * (the status line is already on the wire).
     */
    public Response stream(BodyWriter writer) { return stream(-1, writer); }

    /** Streams a body of exactly {@code contentLength} bytes (Content-Length framing, no chunking); writing more or fewer closes the connection. */
    public Response stream(long contentLength, BodyWriter writer) {
        endless = false;
        if (writer == null) throw new NullPointerException("writer");
        this.streamWriter = writer; this.streamLength = contentLength; this.body = EMPTY; this.file = null; this.socket = null;
        return this;
    }

    /**
     * Sends a file with Content-Length framing using {@code FileChannel.transferTo} (zero-copy where the OS supports it).
     * The caller must have validated the path (path traversal is the static-file handler's job, not the engine's).
     * The file must not change size while it is being sent.
     */
    public Response file(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("not a regular file: " + path);
        this.fileLength = Files.size(path); this.file = path; this.body = EMPTY; this.streamWriter = null; this.socket = null;
        return this;
    }

    public Response body(String text) { return body(text.getBytes(StandardCharsets.UTF_8)); }

    /** Convenience: {@code text/plain; charset=utf-8} body. */
    public Response text(String text) { contentType("text/plain; charset=utf-8"); return body(text); }

    public byte[] body() { return body; }

    /**
     * Puts something around the writer of a streamed body (event streams included), if there is one: to watch what is
     * written, or to run it with something bound.
     */
    public Response wrapStream(java.util.function.UnaryOperator<BodyWriter> around) {
        if (streamWriter != null) streamWriter = java.util.Objects.requireNonNull(around.apply(streamWriter));
        return this;
    }

    /** Answers with a stream of server-sent events that lasts until {@code source} returns. */
    public Response events(EventStream.Source source) {
        java.util.Objects.requireNonNull(source);
        contentType("text/event-stream");
        setHeader("Cache-Control", "no-store");
        stream(out -> {
            try {
                out.flush();
                source.run(new EventStream(out));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        endless = true;
        return this;
    }

    /**
     * Turns this request into a WebSocket. The handshake, including the origin check, happens when the handler returns;
     * a request that fails it gets an error response. HTTP/1.1 only. A status, body, stream or file set after this takes its place.
     */
    public Response webSocket(SocketHandler handler) {
        int longest = handler.maxMessageBytes();
        if (longest != 0 && (longest < 125 || longest > 1 << 28)) throw new IllegalArgumentException("maxMessageBytes: " + longest);
        this.socket = handler;
        return this;
    }

    SocketHandler socket() { return socket; }
    BodyWriter streamWriter() { return streamWriter; }

    boolean endless() { return endless; }
    long streamLength() { return streamLength; }
    Path file() { return file; }
    long fileLength() { return fileLength; }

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
