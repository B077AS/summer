package io.github.b077as.summer.http;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Runs the handler for one request and writes whatever response it built (buffered, streamed or a file). Shared by the non-blocking
 * plaintext connections and the blocking TLS connections: they only differ in how bytes reach the socket ({@link Out}).
 */
final class ResponseSender {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");
    private static final byte[] CRLF = {'\r', '\n'};
    private static final byte[] LAST_CHUNK = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** How bytes get to the client. Both methods return only when everything was written (blocking or parking the caller). */
    interface Out {
        void write(ByteBuffer[] bufs) throws IOException;
        /** Sends {@code size} bytes of the file from position 0. */
        void transferFile(FileChannel file, long size) throws IOException;
        /** Writes the head of the 101 answer and hands the connection over to the socket. */
        void upgrade(byte[] head, SocketHandler handler, Request request, WsUpgrade.Accepted accepted) throws IOException;
    }

    private final HttpServer server;
    private final ServerConfig cfg;

    ResponseSender(HttpServer server, ServerConfig cfg) { this.server = server; this.cfg = cfg; }

    /** Runs the handler, or the plaintext policy instead of it, and returns what is to be sent. */
    Response respond(Request req) {
        if (server.tlsRequiredFor(req)) return plaintextAnswer(req);
        Exchange ex = new Exchange(req);
        try {
            server.handler.handle(ex);
        } catch (Throwable t) {
            BodyException broken = req.stream == null ? null : req.stream.failure();
            if (broken != null) {                    // the client's doing, whatever the handler made of it
                LOG.log(System.Logger.Level.DEBUG, "the body of {0} did not arrive: {1}", req, broken.getMessage());
                return new Response().status(broken.status()).header("X-Content-Type-Options", "nosniff");
            }
            LOG.log(System.Logger.Level.WARNING, "handler failed for " + req + ": " + t, t);
            return failure();
        } finally {
            Thread.interrupted();                    // left by the handler: it would break the writing, and the next request
        }
        return ex.response();
    }

    /** Says nothing about what went wrong; whatever the route had set on its own response is gone with it. */
    static Response failure() {
        return new Response().status(500).text("Internal Server Error").header("X-Content-Type-Options", "nosniff");
    }

    /** @return true if the connection must be closed after this response */
    boolean handle(Request req, boolean closeAfter, Out out) throws IOException {
        long t0 = cfg.listener != null ? System.nanoTime() : 0;
        boolean plaintext = server.tlsRequiredFor(req);
        Response res = respond(req);
        boolean forceClose = plaintext && (cfg.plaintext == PlaintextPolicy.REJECT || res.status() != 308);
        if (res.socket() != null && !plaintext) {
            Response refusal = new Response();
            WsUpgrade.Accepted accepted = server.isDraining() ? null : WsUpgrade.accept(req, res.socket(), refusal);
            if (accepted != null) {
                if (cfg.listener != null) server.notifyCompleted(req, 101, System.nanoTime() - t0);
                out.upgrade(accepted.head(), res.socket(), req, accepted);
                return false;
            }
            res = server.isDraining() ? new Response().status(503) : refusal;
        }
        boolean close = closeAfter || forceClose || server.isDraining();
        if (req.stream != null) {
            req.stream.responding();
            close |= !req.stream.ended();        // nobody will read the rest, so no next request can be found behind it
        }
        try {
            close |= send(req, res, close, out);
        } finally {
            if (cfg.listener != null) server.notifyCompleted(req, res.status(), System.nanoTime() - t0);
        }
        return close;
    }

    private Response plaintextAnswer(Request req) {
        String host = req.headers().first("host");
        if (cfg.plaintext == PlaintextPolicy.REDIRECT && host != null && !host.isEmpty() && req.rawPath().startsWith("/")) {
            String query = req.rawQuery() == null ? "" : "?" + req.rawQuery();       // not the target: that may hold a host of its own
            return new Response().status(Status.PERMANENT_REDIRECT).header("Location", "https://" + host + req.rawPath() + query).header("Cache-Control", "no-store");
        }
        return new Response().status(Status.FORBIDDEN).text("TLS is required");
    }

    /** Writes the response in whatever form the handler chose. @return true if the connection must be closed afterwards */
    private boolean send(Request req, Response res, boolean closeAfter, Out out) throws IOException {
        int status = res.status();
        boolean head = req.method() == Method.HEAD;
        boolean bodiless = status == 204 || status == 304;
        if (res.streamWriter() != null && !bodiless) return sendStream(req, res, closeAfter, head, out);
        if (res.file() != null && !bodiless) return sendFile(req, res, closeAfter, head, out);
        out.write(ResponseWriter.serialize(res, req.method(), !closeAfter, req.isHttp10()));
        return false;
    }

    private boolean sendStream(Request req, Response res, boolean closeAfter, boolean head, Out out) throws IOException {
        long len = res.streamLength();
        ResponseWriter.Framing framing = len >= 0 ? ResponseWriter.Framing.FIXED : (req.isHttp10() ? ResponseWriter.Framing.CLOSE_DELIMITED : ResponseWriter.Framing.CHUNKED);
        boolean mustClose = closeAfter || framing == ResponseWriter.Framing.CLOSE_DELIMITED;
        out.write(new ByteBuffer[]{ResponseWriter.head(res, framing, len, !mustClose, req.isHttp10())});
        if (head) return mustClose;
        BodyOut body = new BodyOut(out, framing, len);
        try {
            server.writeBody(res, body);
            body.finish();
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "streaming response for " + req + " failed after the head was sent: " + e);
            return true;                                              // cannot undo the status line: the only honest signal is closing
        }
        return mustClose;
    }

    private boolean sendFile(Request req, Response res, boolean closeAfter, boolean head, Out out) throws IOException {
        long size = res.fileLength();
        ByteBuffer[] first = {ResponseWriter.head(res, ResponseWriter.Framing.FIXED, size, !closeAfter, req.isHttp10())};
        if (head || size == 0) {
            out.write(first);
            return closeAfter;
        }
        FileChannel fc = open(res.file(), size);     // before the head: until that is out, there is another answer to give
        if (fc == null) {
            out.write(ResponseWriter.serialize(failure(), req.method(), !closeAfter, req.isHttp10()));
            return closeAfter;
        }
        try (fc) {
            out.write(first);
            out.transferFile(fc, size);
        }
        return closeAfter;
    }

    /** Null if the file is not what it was when the handler chose it. */
    private static FileChannel open(Path file, long size) {
        FileChannel fc = null;
        try {
            fc = FileChannel.open(file, StandardOpenOption.READ);
            if (fc.size() == size) return fc;
            LOG.log(System.Logger.Level.WARNING, "file changed size before it was sent: {0}", file);
            fc.close();
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "cannot send file {0}: {1}", file, e.toString());
        }
        return null;
    }

    /**
     * The OutputStream a {@link BodyWriter} sees: frames bytes as chunks, or enforces an exact length. Buffers 8 KB; {@code flush()} pushes.
     * Whoever kept it cannot write once the body has ended: that would land in the next response. Synchronized for the same reason.
     */
    private static final class BodyOut extends OutputStream {
        private final Out out;
        private final ResponseWriter.Framing framing;
        private final long limit;
        private long written;
        private final byte[] buf = new byte[8192];
        private int n;
        private boolean ended;

        BodyOut(Out out, ResponseWriter.Framing framing, long limit) { this.out = out; this.framing = framing; this.limit = limit; }

        @Override public synchronized void write(int b) throws IOException { open(); if (n == buf.length) flushBuffer(); buf[n++] = (byte) b; written++; check(); }

        @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
            open();
            written += len;
            check();
            if (len >= buf.length) { flushBuffer(); emit(b, off, len); return; }
            if (n + len > buf.length) flushBuffer();
            System.arraycopy(b, off, buf, n, len);
            n += len;
        }

        @Override public synchronized void flush() throws IOException { open(); flushBuffer(); }

        private void open() throws IOException { if (ended) throw new IOException("this response has ended"); }

        synchronized void finish() throws IOException {
            ended = true;
            flushBuffer();
            if (framing == ResponseWriter.Framing.CHUNKED) out.write(new ByteBuffer[]{ByteBuffer.wrap(LAST_CHUNK)});
            else if (framing == ResponseWriter.Framing.FIXED && written != limit) throw new IOException("declared " + limit + " bytes but wrote " + written);
        }

        private void check() throws IOException {
            if (framing == ResponseWriter.Framing.FIXED && written > limit) throw new IOException("more than the declared " + limit + " bytes written");
        }

        private void flushBuffer() throws IOException { if (n > 0) { emit(buf, 0, n); n = 0; } }

        private void emit(byte[] b, int off, int len) throws IOException {
            if (len == 0) return;
            if (framing == ResponseWriter.Framing.CHUNKED) {
                byte[] size = (Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.US_ASCII);
                out.write(new ByteBuffer[]{ByteBuffer.wrap(size), ByteBuffer.wrap(b, off, len), ByteBuffer.wrap(CRLF)});
            } else {
                out.write(new ByteBuffer[]{ByteBuffer.wrap(b, off, len)});
            }
        }
    }
}
