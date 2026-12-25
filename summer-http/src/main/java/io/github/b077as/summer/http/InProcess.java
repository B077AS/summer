package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;

/**
 * The in-process transport: runs a {@link Handler} on a request built in memory, with no socket, no port and no parsing.
 * This is what {@code summer-test} (and desktop shells like Jolt) build on. Failure behaviour matches the real server:
 * an exception in the handler becomes a generic 500.
 *
 * <pre>{@code
 * InProcess.Result r = InProcess.get("/users/7").header("Accept", "application/json").send(handler);
 * }</pre>
 */
public final class InProcess {
    private InProcess() {}

    public static Call get(String target) { return new Call(Method.GET, target); }
    public static Call post(String target) { return new Call(Method.POST, target); }
    public static Call put(String target) { return new Call(Method.PUT, target); }
    public static Call delete(String target) { return new Call(Method.DELETE, target); }
    public static Call request(Method method, String target) { return new Call(method, target); }

    public static final class Call {
        private final Method method;
        private final String target;
        private final Headers headers = new Headers();
        private byte[] body = new byte[0];
        private TlsInfo tls;
        private java.net.SocketAddress remote;

        private Call(Method method, String target) {
            if (!target.startsWith("/") && !target.equals("*")) throw new IllegalArgumentException("target must start with /: " + target);
            this.method = method; this.target = target;
        }

        public Call header(String name, String value) { headers.add(name, value); return this; }
        /** Pretends the request arrived over TLS with this handshake result (for testing mTLS-aware code without a socket). */
        public Call tls(TlsInfo tls) { this.tls = tls; return this; }
        /** Pretends the request came from this peer. */
        public Call from(java.net.SocketAddress remote) { this.remote = remote; return this; }
        public Call body(byte[] body) { this.body = body; return this; }
        public Call body(String text) { this.body = text.getBytes(StandardCharsets.UTF_8); return this; }

        public Result send(Handler handler) {
            int q = target.indexOf('?');
            String path = q < 0 ? target : target.substring(0, q);
            String query = q < 0 ? null : target.substring(q + 1);
            Request req = new Request(method, target, path, query, false, headers, body, remote, tls);
            Exchange ex = new Exchange(req);
            Response res = ex.response();
            try {
                handler.handle(ex);
            } catch (Throwable t) {
                res = ResponseSender.failure();
            }
            boolean bodiless = method == Method.HEAD || res.status() == 204 || res.status() == 304;
            return new Result(res.status(), res.headers(), bodiless ? new byte[0] : bytes(res));
        }
    }

    /** What the server would have sent: a streamed or file body is produced here. */
    private static byte[] bytes(Response res) {
        try {
            if (res.file() != null) return java.nio.file.Files.readAllBytes(res.file());
            if (res.streamWriter() == null) return res.body();
            var out = new java.io.ByteArrayOutputStream();
            res.streamWriter().writeTo(out);
            return out.toByteArray();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public record Result(int status, Headers headers, byte[] body) {
        public String text() { return new String(body, StandardCharsets.UTF_8); }
        public String header(String name) { return headers.first(name); }
    }
}
