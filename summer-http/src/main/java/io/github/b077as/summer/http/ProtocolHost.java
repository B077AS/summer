package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Objects;

/** The engine's side of a replacement {@link Protocol}, for one connection. */
final class ProtocolHost implements Protocol.Host {
    private final HttpServer server;
    private final ServerConfig cfg;
    private final InputStream in;
    private final OutputStream out;
    private final Runnable abort;
    private final SocketAddress remote;
    private final TlsInfo tls;

    ProtocolHost(HttpServer server, ServerConfig cfg, InputStream in, OutputStream out, Runnable abort, SocketAddress remote,
                 TlsInfo tls) {
        this.server = server;
        this.cfg = cfg;
        this.abort = abort;
        this.remote = remote;
        this.tls = tls;
        LostWakeups wakeups = new LostWakeups();         // a protocol reads and writes at once: see LostWakeups
        this.in = new InputStream() {
            @Override public int read() throws IOException {
                wakeups.readingThread();
                return in.read();
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                wakeups.readingThread();
                return in.read(b, off, len);
            }

            @Override public int available() throws IOException { return in.available(); }
        };
        this.out = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

            @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
                wakeups.write(out, b, off, len);
            }
        };
    }

    @Override public InputStream in() { return in; }
    @Override public OutputStream out() { return out; }
    @Override public SocketAddress remote() { return remote; }
    @Override public TlsInfo tls() { return tls; }
    @Override public boolean draining() { return server.isDraining(); }
    @Override public void close() { abort.run(); }

    @Override public Protocol.Limits limits() {
        return new Protocol.Limits(cfg.maxConcurrentStreams, cfg.maxHeaderBytes, cfg.maxHeaderCount, cfg.maxBodyBytes,
                Duration.ofNanos(cfg.headerTimeoutNanos), Duration.ofNanos(cfg.bodyTimeoutNanos),
                Duration.ofNanos(cfg.idleTimeoutNanos), Duration.ofNanos(cfg.writeTimeoutNanos));
    }

    @Override public void timedOut(String phase) {
        server.timeouts.increment();
        server.notifyTimedOut(remote, phase);
    }

    // ---- requests: the library is not trusted to have checked anything

    @Override public Request request(String method, String target, Headers headers, byte[] body) {
        byte[] verb = method.getBytes(StandardCharsets.UTF_8);
        Method m = Method.parse(verb, 0, verb.length);
        require(m != null, "unknown method");
        require(target.startsWith("/") || target.equals("*") && m == Method.OPTIONS, "invalid target");
        require(target.length() <= cfg.maxRequestLine, "target too long");
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            require(c > 0x20 && c < 0x7f && c != '#', "invalid character in the target");
        }
        require(!Http1Parser.backslashInPath(target), "backslash in the path");
        require(headers.size() <= cfg.maxHeaderCount, "too many headers");
        Objects.requireNonNull(body);
        require(body.length <= cfg.maxBodyBytes, "body too large");

        Headers copy = new Headers();
        String host = null;
        boolean length = false;
        long bytes = target.length();
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.nameAt(i);
            String value = headers.valueAt(i);
            checkField(name, value);
            bytes += name.length() + value.length();
            switch (name) {
                case "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade" ->
                        require(false, "connection-specific header");
                case "te" -> require(value.equalsIgnoreCase("trailers"), "te other than trailers");
                case "host" -> {
                    require(host == null, "two hosts");
                    host = value;
                }
                case "content-length" -> {
                    require(!length && value.equals(Integer.toString(body.length)), "content-length differs from the body");
                    length = true;
                }
                default -> { }
            }
            copy.add(name, value);
        }
        require(bytes <= cfg.maxHeaderBytes, "headers too large");
        require(host != null && !host.isEmpty() && Http1Parser.validHost(host), "missing or invalid host");

        int q = target.indexOf('?');
        Request request = new Request(m, target, q < 0 ? target : target.substring(0, q), q < 0 ? null : target.substring(q + 1),
                false, copy, body, remote, tls);
        request.overHttp2();
        server.requests.increment();
        return request;
    }

    private static void checkField(String name, String value) {
        require(!name.isEmpty(), "empty header name");
        for (int i = 0; i < name.length(); i++) require(HeaderChars.isTokenChar(name.charAt(i)), "invalid header name");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            require(c <= 0xff && HeaderChars.isValueByte((byte) c), "invalid character in a header value");
        }
        int n = value.length();
        require(n == 0 || value.charAt(0) > ' ' && value.charAt(n - 1) > ' ', "space around a header value");
    }

    private static void require(boolean ok, String why) {
        if (!ok) throw new IllegalArgumentException(why);
    }

    // ---- responses

    @Override public void respond(Request request, Protocol.Reply reply) throws IOException {
        long start = cfg.listener != null ? System.nanoTime() : 0;
        Response response = server.sender.respond(request);
        if (response.socket() != null) {                     // no WebSocket over HTTP/2 (RFC 8441) yet
            response = new Response().status(426).text("WebSocket needs HTTP/1.1");
        }
        try {
            send(request, response, reply);
        } finally {
            if (cfg.listener != null) server.notifyCompleted(request, response.status(), System.nanoTime() - start);
        }
    }

    private void send(Request request, Response response, Protocol.Reply reply) throws IOException {
        int status = response.status();
        boolean head = request.method() == Method.HEAD;
        boolean bodiless = status == 204 || status == 304;
        boolean streamed = response.streamWriter() != null && !bodiless;
        boolean file = response.file() != null && !bodiless;
        long length = bodiless ? -1 : streamed ? response.streamLength() : file ? response.fileLength() : response.body().length;
        boolean last = head || bodiless || !streamed && length == 0;

        reply.head(status, headers(response, length), length, last);
        if (last) return;
        Exact body = new Exact(reply.body(), length);
        if (streamed) {
            server.writeBody(response, body);
        } else if (file) {
            Files.copy(response.file(), body);
        } else {
            body.write(response.body());
        }
        body.close();
    }

    private static Headers headers(Response response, long length) {
        Headers from = response.headers();
        Headers to = new Headers();
        for (int i = 0; i < from.size(); i++) {
            String name = from.nameAt(i);
            switch (name) {
                case "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "content-length" -> { }
                default -> to.add(name, from.valueAt(i));
            }
        }
        if (!to.contains("date")) {
            byte[] line = HttpDate.headerLine();             // "date: ...\r\n"
            to.add("date", new String(line, 6, line.length - 8, StandardCharsets.US_ASCII));
        }
        if (length >= 0) to.add("content-length", Long.toString(length));
        return to;
    }

    /**
     * Holds a body to the length that was announced: nothing more goes out, and a short one does not end the stream.
     * Nothing goes out after the end either, whoever kept this and on whatever thread.
     */
    private static final class Exact extends OutputStream {
        private final OutputStream out;
        private final long declared;
        private long written;
        private boolean ended;

        Exact(OutputStream out, long declared) {
            this.out = out;
            this.declared = declared;
        }

        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            open();
            written += len;
            if (declared >= 0 && written > declared) throw new IOException("more than the declared " + declared + " bytes written");
            out.write(b, off, len);
        }

        @Override public synchronized void flush() throws IOException {
            open();
            out.flush();
        }

        private void open() throws IOException { if (ended) throw new IOException("this response has ended"); }

        @Override public synchronized void close() throws IOException {
            ended = true;
            if (declared >= 0 && written != declared) throw new IOException("declared " + declared + " bytes but wrote " + written);
            out.close();
        }
    }
}
