package io.github.b077as.summer.http;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * One parsed HTTP request. The engine has already enforced framing, limits and header syntax; the path is the RAW
 * (still percent-encoded, not normalized) path: normalization happens exactly once, in the router of {@code summer-web}.
 */
public final class Request {
    private final Method method;
    private final String target;
    private final String rawPath;
    private final String rawQuery;
    private final boolean http10;
    private final Headers headers;
    private volatile byte[] body;          // null: still in the stream
    final BodyStream stream;               // null: it was complete before the handler was called
    private final SocketAddress remote;
    private final TlsInfo tls;
    private boolean http2;
    private volatile String route;

    Request(Method method, String target, String rawPath, String rawQuery, boolean http10, Headers headers, byte[] body,
            SocketAddress remote, TlsInfo tls) {
        this(method, target, rawPath, rawQuery, http10, headers, body, null, remote, tls);
    }

    Request(Method method, String target, String rawPath, String rawQuery, boolean http10, Headers headers, byte[] body, BodyStream stream,
            SocketAddress remote, TlsInfo tls) {
        this.stream = stream;
        this.method = method; this.target = target; this.rawPath = rawPath; this.rawQuery = rawQuery;
        this.http10 = http10; this.headers = headers; this.body = body; this.remote = remote; this.tls = tls;
    }

    public Method method() { return method; }
    /** The request target exactly as sent, e.g. {@code /users/7?x=1}. */
    public String target() { return target; }
    /** Path without the query, still percent-encoded. Starts with {@code /} (or is {@code *} for OPTIONS). */
    public String rawPath() { return rawPath; }
    /** Query string without the leading {@code ?}, or null when there is none. */
    public String rawQuery() { return rawQuery; }
    public boolean isHttp10() { return http10; }
    /** {@code HTTP/1.0}, {@code HTTP/1.1} or {@code HTTP/2}. */
    public String protocol() { return http2 ? "HTTP/2" : http10 ? "HTTP/1.0" : "HTTP/1.1"; }
    void overHttp2() { http2 = true; }
    public Headers headers() { return headers; }
    /**
     * The whole body, size-checked; an empty array when there is none. Do not modify. One that {@link #isStreamed() still arrives}
     * is waited for and kept in memory.
     *
     * @throws UncheckedIOException with a {@link BodyException}, if it does not arrive
     */
    public byte[] body() {
        byte[] all = body;
        if (all != null) return all;
        synchronized (this) {
            if (body != null) return body;
            if (stream.started()) throw new IllegalStateException("the body is being read from bodyStream(): it cannot be had as a whole any more");
            try {
                return body = stream.readAll();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** The body as a stream. One that {@link #isStreamed() still arrives} can be read once, and until the response is sent. */
    public InputStream bodyStream() {
        byte[] all = body;
        return all == null ? stream : new ByteArrayInputStream(all);
    }

    public String bodyText() { return new String(body(), StandardCharsets.UTF_8); }

    /** True when the handler was called before the body was complete, see {@link Handler#maxBodyBytes}. */
    public boolean isStreamed() { return stream != null; }

    /** What the body takes from the connection's share. */
    int counted() { return stream != null ? 0 : body.length; }

    boolean hasBody() { return stream != null || body.length != 0; }

    /** For the routing: the pattern that matched, such as {@code /users/{id}}. */
    public void route(String pattern) { route = pattern; }

    /** The pattern of the route that took this request, or null. Unlike paths there are few of them, so it is what to count by. */
    public String route() { return route; }
    /** Peer address, or null for in-process requests. */
    public SocketAddress remoteAddress() { return remote; }
    /** True when the connection is TLS. */
    public boolean isSecure() { return tls != null; }
    /** What the TLS handshake established (protocol, cipher, SNI name, verified client certificate); null for plaintext and in-process requests. */
    public TlsInfo tls() { return tls; }

    /** Without the query, which may hold a password reset token or the like: this ends up in logs. */
    @Override public String toString() { return method + " " + rawPath; }
}
