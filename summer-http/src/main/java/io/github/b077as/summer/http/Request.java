package io.github.b077as.summer.http;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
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
    private final byte[] body;
    private final SocketAddress remote;
    private final TlsInfo tls;
    private boolean http2;

    Request(Method method, String target, String rawPath, String rawQuery, boolean http10, Headers headers, byte[] body,
            SocketAddress remote, TlsInfo tls) {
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
    /** The whole body (already read and size-checked; empty array when there is none). Do not modify. */
    public byte[] body() { return body; }
    public InputStream bodyStream() { return new ByteArrayInputStream(body); }
    public String bodyText() { return new String(body, StandardCharsets.UTF_8); }
    /** Peer address, or null for in-process requests. */
    public SocketAddress remoteAddress() { return remote; }
    /** True when the connection is TLS. */
    public boolean isSecure() { return tls != null; }
    /** What the TLS handshake established (protocol, cipher, SNI name, verified client certificate); null for plaintext and in-process requests. */
    public TlsInfo tls() { return tls; }

    /** Without the query, which may hold a password reset token or the like: this ends up in logs. */
    @Override public String toString() { return method + " " + rawPath; }
}
