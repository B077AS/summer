package io.github.b077as.summer.http;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SocketChannel;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * One TLS connection: a single virtual thread owns it from the handshake to the close, using blocking JSSE sockets. (The plaintext path uses
 * selector loops; TLS keeps the simplest correct model first. Measured cost over plaintext on the same server: about 13% CPU per request.)
 *
 * Timeouts cannot use socket timeouts (a slow client dripping bytes would defeat per-read timeouts), so a sweeper thread checks absolute
 * deadlines ({@link #sweep}) and aborts the connection by closing the underlying socket, which unblocks the virtual thread.
 */
final class TlsConnection implements RequestAssembler.Sink, ResponseSender.Out, BodyStream.Transport, Runnable, Swept {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    private static final int PIECE = 64 * 1024;
    private static final long LINGER_NANOS = 2_000_000_000L;

    private record Item(Request request, byte[] errorBytes, boolean closeAfter) {}

    private final HttpServer server;
    private final ServerConfig cfg;
    private final SocketChannel raw;
    private final byte[] firstBytes;
    private final SocketAddress remote;
    private final long acceptedAt = System.nanoTime();
    private final RequestMemory.Share share;

    private SSLSocket ssl;
    private OutputStream out;
    private RequestAssembler assembler;
    private byte[] input;
    private final ArrayDeque<Item> pending = new ArrayDeque<>();
    private volatile boolean closed;
    private volatile boolean handshaking = true;
    private volatile boolean blockedInRead;
    private volatile long writeStart;          // nanoTime while a write is in progress, else 0
    private volatile long lingerSince;         // nanoTime when the last answer was sent and only the client's close is awaited; 0 = not
    private volatile long lastActive = System.nanoTime();
    private boolean opened;
    private boolean h2;
    private volatile Protocol.Session http2;
    private volatile WsSession socket;

    TlsConnection(HttpServer server, ServerConfig cfg, SocketChannel raw, byte[] firstBytes, SocketAddress remote) {
        this.server = server; this.cfg = cfg; this.raw = raw; this.firstBytes = firstBytes; this.remote = remote;
        this.share = new RequestMemory.Share(server.memory);
    }

    @Override public void run() {
        server.swept.add(this);
        try {
            handshake();
            if (closed) return;
            if (h2) http2.run();
            else loop();
            if (socket != null) socket.run(ssl.getInputStream(), ssl.getOutputStream());
        } catch (IOException | RuntimeException e) {
            if (handshaking) { server.tlsHandshakeFailures.increment(); LOG.log(System.Logger.Level.DEBUG, "TLS handshake with {0} failed: {1}", remote, e.toString()); }
            else LOG.log(System.Logger.Level.DEBUG, "TLS connection {0} ended: {1}", remote, e.toString());
        } finally {
            closeConnection();
        }
    }

    private void handshake() throws IOException {
        raw.configureBlocking(true);
        ssl = (SSLSocket) server.tls.current().getSocketFactory().createSocket(raw.socket(), new ByteArrayInputStream(firstBytes), false);
        ssl.setUseClientMode(false);
        TlsConfig tc = server.tls.config();
        SSLParameters p = ssl.getSSLParameters();
        p.setProtocols(tc.protocols);
        p.setCipherSuites(tc.cipherSuites != null ? tc.cipherSuites : supportedDefaults(ssl));
        p.setApplicationProtocols(cfg.http2 ? new String[]{"h2", "http/1.1"} : new String[]{"http/1.1"});
        switch (tc.clientAuth) {
            case NEED -> p.setNeedClientAuth(true);
            case WANT -> p.setWantClientAuth(true);
            case NONE -> { }
        }
        ssl.setSSLParameters(p);
        ssl.startHandshake();                                          // a sweeper deadline (header timeout) bounds this
        SSLSession session = ssl.getSession();
        // a resumed session brings the certificate from when it began, and the JDK does not look at its dates again
        for (X509Certificate c : clientCertificates(session)) {
            try {
                c.checkValidity();
            } catch (CertificateException e) {
                session.invalidate();
                throw new SSLException("the client certificate is out of date", e);
            }
        }
        TlsInfo info = new TlsInfo(session.getProtocol(), session.getCipherSuite(), emptyToNull(ssl.getApplicationProtocol()), serverName(session), clientCertificates(session));
        handshaking = false;
        server.tlsHandshakes.increment();
        out = ssl.getOutputStream();
        h2 = "h2".equals(info.applicationProtocol());
        if (h2) http2 = server.http2(ssl.getInputStream(), out, this::abort, remote, info);
        else assembler = new RequestAssembler(cfg, this, () -> remote, info, share);
        opened = true;
        server.notifyOpened(remote);
    }

    private void loop() throws IOException {
        input = new byte[8192];
        while (!closed) {
            if (!read()) return;
            while (!pending.isEmpty()) {
                if (pending.size() > cfg.maxPipeline) return;          // pipeline abuse
                Item it = pending.poll();
                if (it.request == null) { write(new ByteBuffer[]{ByteBuffer.wrap(it.errorBytes)}); linger(); return; }
                BodyStream body = it.request.stream;
                boolean last;
                try {
                    last = server.sender.handle(it.request, it.closeAfter, this);
                } finally {
                    if (body != null) body.release();
                }
                if (last) {
                    if (body != null) linger();                        // the client may still be sending
                    return;
                }
                share.free(it.request.counted());
                if (socket != null) return;
                lastActive = System.nanoTime();
            }
            if (assembler.isClosing() || server.isDraining() && assembler.isIdle()) return;
        }
    }

    /** False at the end of what the client sends. */
    private boolean read() throws IOException {
        blockedInRead = true;
        int n;
        try { n = ssl.getInputStream().read(input); } finally { blockedInRead = false; }
        if (n < 0) return false;
        lastActive = System.nanoTime();
        assembler.onData(input, 0, n);
        return true;
    }

    // ---- a body that is read while it arrives

    @Override public long streamLimit(Request head) { return server.streamLimit(head); }

    @Override public BodyStream.Transport transport() { return this; }

    @Override public void bodyFailed() { server.parseErrors.increment(); }

    @Override public void askForBody() throws IOException { write(new ByteBuffer[]{ByteBuffer.wrap(ResponseWriter.CONTINUE)}); }

    @Override public void taken(int n) { }

    /** The handler runs on the thread that reads, so it reads for itself. */
    @Override public boolean pull() throws IOException {
        try {
            if (!read()) assembler.abandon(400, "the client closed the connection in the middle of the body");
        } catch (IOException e) {
            assembler.abandon(400, "the connection broke in the middle of the body");
        }
        return true;
    }

    /** Never: {@link #sweep} ends a connection whose client is too slow. */
    @Override public void timedOut() { }

    /** As in {@link Connection}: a client busy uploading would see a reset instead of the answer. The sweeper ends it. */
    private void linger() throws IOException {
        lingerSince = System.nanoTime();
        ssl.shutdownOutput();
        ByteBuffer unwanted = ByteBuffer.allocate(8192);
        while (raw.read(unwanted.clear()) >= 0) { }                    // as it comes, still encrypted
    }

    // ---- RequestAssembler.Sink (called from onData on this same thread)

    @Override public void request(Request r, boolean closeAfter) { pending.add(new Item(r, null, closeAfter)); server.requests.increment(); }

    @Override public void rejected(ParseException e) {
        server.parseErrors.increment();
        server.notifyRejected(remote, e);
        pending.add(new Item(null, ResponseWriter.error(e.status), true));
    }

    /** Only when no earlier response is due, or the client would take it for a part of that one (as in {@link Connection}). */
    @Override public void sendContinue() {
        if (!pending.isEmpty()) return;
        try { write(new ByteBuffer[]{ByteBuffer.wrap(ResponseWriter.CONTINUE)}); } catch (IOException e) { abort(); }
    }

    @Override public void overflow() { abort(); }

    // ---- ResponseSender.Out

    @Override public void write(ByteBuffer[] bufs) throws IOException {
        writeStart = System.nanoTime();
        try {
            int total = 0;
            for (ByteBuffer b : bufs) total += b.remaining();
            if (total <= 16 * 1024) {                                  // one TLS record for the common small response
                byte[] all = new byte[total];
                int pos = 0;
                for (ByteBuffer b : bufs) { int r = b.remaining(); b.get(all, pos, r); pos += r; }
                out.write(all);
            } else {
                for (ByteBuffer b : bufs) {
                    byte[] all;
                    int at = 0, left = b.remaining();
                    if (b.hasArray()) { all = b.array(); at = b.arrayOffset() + b.position(); b.position(b.limit()); }
                    else { all = new byte[left]; b.get(all); }
                    for (int n; left > 0; at += n, left -= n) {
                        n = Math.min(left, PIECE);
                        out.write(all, at, n);
                        writeStart = System.nanoTime();                // the client reads: more time, as for a file
                    }
                }
            }
            out.flush();
        } finally { writeStart = 0; }
    }

    @Override public void upgrade(byte[] head, SocketHandler handler, Request request, WsUpgrade.Accepted accepted) throws IOException {
        write(new ByteBuffer[]{ByteBuffer.wrap(head)});
        socket = new WsSession(server, cfg, handler, request, accepted, this::abort);
    }

    @Override public void transferFile(FileChannel file, long size) throws IOException {
        ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
        long pos = 0;
        while (pos < size) {
            buf.clear();
            int n = file.read(buf, pos);
            if (n < 0) throw new IOException("file shrank while being sent");
            buf.flip();
            pos += n;
            write(new ByteBuffer[]{buf});
        }
    }

    // ---- lifecycle

    /** Sweeper thread: enforce absolute deadlines. */
    @Override public void sweep(long now) {
        if (closed) {                                                  // but closeConnection may be waiting for the client's close_notify (TLS 1.2)
            long since = writeStart;
            if (since != 0 && now - since > cfg.writeTimeoutNanos) abort();
            return;
        }
        if (lingerSince != 0) { if (server.isDraining() || now - lingerSince > LINGER_NANOS) abort(); return; }
        if (handshaking) { if (now - acceptedAt > cfg.headerTimeoutNanos) { server.timeouts.increment(); server.notifyTimedOut(remote, "handshake"); abort(); } return; }
        Protocol.Session h = http2;
        if (h != null) { h.sweep(now); return; }
        WsSession w = socket;
        if (w != null) { w.sweep(now); return; }
        long ws = writeStart;
        if (ws != 0 && now - ws > cfg.writeTimeoutNanos) { server.timeouts.increment(); server.notifyTimedOut(remote, "write"); abort(); return; }
        BodyStream body = assembler.stream();
        if (body != null) {
            if (body.expired(now)) { server.timeouts.increment(); server.notifyTimedOut(remote, "body"); body.fail(408, "the body came too slowly"); abort(); }
            return;
        }
        if (!blockedInRead) return;
        switch (assembler.waiting()) {
            case IDLE -> { if (server.isDraining() || now - lastActive > cfg.idleTimeoutNanos) abort(); }
            case HEAD -> { long s = assembler.phaseStartNanos(); if (s != 0 && now - s > cfg.headerTimeoutNanos) { server.timeouts.increment(); server.notifyTimedOut(remote, "header"); abort(); } }
            case BODY -> { if (now - assembler.phaseStartNanos() > cfg.bodyTimeoutNanos) { server.timeouts.increment(); server.notifyTimedOut(remote, "body"); abort(); } }
            case CLOSED -> { }
        }
    }

    /** Any thread: cut the connection now (unblocks a virtual thread stuck in read or write). */
    @Override public void abort() {
        closed = true;
        try { raw.close(); } catch (IOException ignored) { }
    }

    private void closeConnection() {
        boolean wasClosed = closed;
        closed = true;
        if (ssl != null && !wasClosed && !handshaking) {
            writeStart = System.nanoTime();                            // a peer that never reads or answers our close_notify must not hang us: the sweeper aborts
            try { ssl.close(); } catch (IOException ignored) { } finally { writeStart = 0; }
        }
        try { raw.close(); } catch (IOException ignored) { }
        share.close();
        server.swept.remove(this);
        if (opened) server.notifyClosed(remote);
        server.connectionClosed(raw);
    }

    // ---- helpers

    private static volatile String[] defaults;

    /** The secure default suites that this JDK supports (cached: the supported list does not change at runtime). */
    private static String[] supportedDefaults(SSLSocket s) {
        String[] d = defaults;
        if (d == null) {
            java.util.Set<String> supported = java.util.Set.of(s.getSupportedCipherSuites());
            defaults = d = java.util.Arrays.stream(TlsConfig.DEFAULT_SUITES).filter(supported::contains).toArray(String[]::new);
        }
        return d;
    }

    private static String emptyToNull(String s) { return s == null || s.isEmpty() ? null : s; }

    private static String serverName(SSLSession session) {
        if (session instanceof ExtendedSSLSession es) {
            for (SNIServerName n : es.getRequestedServerNames()) if (n instanceof SNIHostName h) return h.getAsciiName();
        }
        return null;
    }

    private static List<X509Certificate> clientCertificates(SSLSession session) {
        try {
            List<X509Certificate> certs = new ArrayList<>();
            for (Certificate c : session.getPeerCertificates()) if (c instanceof X509Certificate x) certs.add(x);
            return certs;
        } catch (SSLPeerUnverifiedException e) {
            return List.of();
        }
    }
}
