package io.github.b077as.summer.http;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * The HTTP/1.1 server: selector loops do the I/O and the parsing, the {@link Handler} runs on a virtual thread
 * (a virtual thread per connection instead cost more CPU per request and about ten times the memory of an idle connection).
 * With {@link ServerConfig.Builder#tls} the same port also serves HTTPS: the first byte of a connection decides.
 *
 * <pre>{@code
 * ServerConfig config = ServerConfig.builder().port(8080).build();
 * try (HttpServer server = HttpServer.start(config, x -> x.response().text("hi"))) {
 *     ...
 * }
 * }</pre>
 */
public final class HttpServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");


    final Handler handler;
    final Executor executor;
    final ResponseSender sender;
    final TlsContexts tls;                                   // null without TLS
    final Set<Swept> swept = ConcurrentHashMap.newKeySet();
    private final Set<Thread> eventStreams = new java.util.HashSet<>();      // guarded by itself
    private final ServerConfig cfg;
    private final ExecutorService ownedExecutor;
    private final ServerSocketChannel serverChannel;
    private final EventLoop[] loops;
    private final Thread[] loopThreads;

    /**
     * On Linux the selector loops run on virtual threads: a request then reaches its handler without another OS thread being
     * woken, which gave about 20% more requests per second at 64 connections on 2 CPUs, at the same p99. On Windows the same
     * change lost about 20%, so elsewhere they are platform threads.
     */
    private static final boolean VIRTUAL_LOOPS = System.getProperty("os.name").startsWith("Linux");

    private static Thread.Builder loopThread() {
        return VIRTUAL_LOOPS ? Thread.ofVirtual() : Thread.ofPlatform().daemon(true);
    }
    private final Thread acceptor;
    private final Thread sweeper;
    private final AtomicInteger connections = new AtomicInteger();
    /** Only with maxConnectionsPerAddress: how many each address has, and which one a connection counts for. */
    private final Map<Object, Integer> perAddress = new ConcurrentHashMap<>();
    private final Map<SocketChannel, Object> countedFor = new ConcurrentHashMap<>();
    private volatile boolean draining;
    private volatile boolean closed;

    final LongAdder requests = new LongAdder();
    final LongAdder parseErrors = new LongAdder();
    final LongAdder timeouts = new LongAdder();
    final LongAdder tlsHandshakes = new LongAdder();
    final LongAdder tlsHandshakeFailures = new LongAdder();
    final LongAdder proxyRefused = new LongAdder();
    final RequestMemory memory;
    private final LongAdder rejectedConnections = new LongAdder();

    private HttpServer(ServerConfig cfg, Handler handler) throws IOException {
        this.cfg = cfg;
        this.memory = new RequestMemory(cfg.maxBufferedBytes);
        this.handler = handler;
        this.sender = new ResponseSender(this, cfg);
        if (cfg.executor == null) { ownedExecutor = Executors.newVirtualThreadPerTaskExecutor(); executor = ownedExecutor; }
        else { ownedExecutor = null; executor = cfg.executor; }
        this.tls = cfg.tls == null ? null : new TlsContexts(cfg.tls);
        if (tls != null && System.getProperty("jdk.tls.rejectClientInitiatedRenegotiation") == null) {
            System.setProperty("jdk.tls.rejectClientInitiatedRenegotiation", "true");      // TLS 1.2 renegotiation is a DoS lever; TLS 1.3 has none
        }

        serverChannel = ServerSocketChannel.open();
        try {
            serverChannel.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            serverChannel.bind(cfg.host == null ? new InetSocketAddress(cfg.port) : new InetSocketAddress(cfg.host, cfg.port), cfg.backlog);
        } catch (IOException | RuntimeException e) {
            serverChannel.close();
            throw e;
        }
        loops = new EventLoop[cfg.loops];
        loopThreads = new Thread[cfg.loops];
        try {
            for (int i = 0; i < loops.length; i++) {
                loops[i] = new EventLoop(cfg, this);
                loopThreads[i] = loopThread().name("summer-http-loop-" + i).start(loops[i]);
            }
        } catch (IOException | RuntimeException | Error e) {      // no more files or threads to be had: nobody would close what there is
            for (EventLoop loop : loops) if (loop != null) loop.stop();
            serverChannel.close();
            throw e;
        }
        sweeper = Thread.ofPlatform().name("summer-http-sweeper").daemon(true).start(this::sweepLoop);
        acceptor = Thread.ofPlatform().name("summer-http-accept").daemon(true).start(this::acceptLoop);
        LOG.log(System.Logger.Level.INFO, "summer-http listening on port {0} ({1} loops{2}{3})", String.valueOf(port()), loops.length, tls != null ? ", TLS enabled, plaintext " + cfg.plaintext : "", cfg.proxyTrusted != null ? ", PROXY protocol required" : "");
    }

    public static HttpServer start(ServerConfig config, Handler handler) throws IOException {
        if (config == null || handler == null) throw new NullPointerException();
        return new HttpServer(config, handler);
    }

    /** The bound port (useful when configured with port 0). */
    public int port() { return ((InetSocketAddress) serverLocalAddress()).getPort(); }

    private SocketAddress serverLocalAddress() {
        try { return serverChannel.getLocalAddress(); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public int activeConnections() { return connections.get(); }
    public long requestsServed() { return requests.sum(); }
    public long rejectedRequests() { return parseErrors.sum(); }
    public long timeouts() { return timeouts.sum(); }
    public long refusedConnections() { return rejectedConnections.sum(); }
    public long tlsHandshakes() { return tlsHandshakes.sum(); }
    public long tlsHandshakeFailures() { return tlsHandshakeFailures.sum(); }
    /** Connections dropped because PROXY protocol is enabled and the peer was not a trusted proxy or sent no valid header. */
    public long proxyRefused() { return proxyRefused.sum(); }
    /** Checks the TLS files now instead of waiting for the reload interval. @return true if a new certificate was loaded */
    public boolean reloadTls() { return tls != null && tls.reloadIfChanged(); }

    boolean isDraining() { return draining; }

    /**
     * Runs a streamed response body. An event stream has no end of its own, so {@link #close} interrupts its thread, which
     * ends the stream properly instead of holding the shutdown until the grace period is over.
     */
    void writeBody(Response response, java.io.OutputStream out) throws IOException {
        if (!response.endless()) {
            try { response.streamWriter().writeTo(out); } finally { Thread.interrupted(); }     // as after a handler
            return;
        }
        Thread self = Thread.currentThread();
        synchronized (eventStreams) {
            if (draining) return;
            eventStreams.add(self);
        }
        try {
            response.streamWriter().writeTo(out);
        } finally {
            synchronized (eventStreams) {
                eventStreams.remove(self);
                Thread.interrupted();                      // ours or the writer's: the end of the response still has to be written
            }
        }
    }
    void connectionClosed(SocketChannel ch) {
        Object client = cfg.maxConnectionsPerAddress == 0 ? null : countedFor.remove(ch);
        if (client != null) perAddress.computeIfPresent(client, (k, n) -> n == 1 ? null : n - 1);
        connections.decrementAndGet();
    }

    /** False if this client has all the connections it may have. */
    private boolean admit(SocketChannel ch, SocketAddress remote) {
        if (cfg.maxConnectionsPerAddress == 0 || cfg.unlimitedAddresses.contains(remote)) return true;
        Object client = client(remote);
        boolean[] room = {false};
        perAddress.compute(client, (k, n) -> {
            int had = n == null ? 0 : n;
            room[0] = had < cfg.maxConnectionsPerAddress;
            return room[0] ? had + 1 : n;
        });
        if (room[0]) countedFor.put(ch, client);
        return room[0];
    }

    /** An IPv6 client owns a whole /64 and could use another address of it each time. */
    static Object client(SocketAddress remote) {
        if (!(remote instanceof InetSocketAddress isa) || isa.getAddress() == null) return remote;
        byte[] ip = isa.getAddress().getAddress();
        return ip.length == 16 ? (Object) java.nio.ByteBuffer.wrap(ip).getLong() : isa.getAddress();
    }

    int countedAddresses() { return perAddress.size() + countedFor.size(); }

    /** What the handler says about a request whose body is over the limit. On a thread that must not end. */
    long streamLimit(Request head) {
        if (tlsRequiredFor(head)) return 0;
        try {
            return handler.maxBodyBytes(head);
        } catch (RuntimeException | Error e) {
            LOG.log(System.Logger.Level.WARNING, "maxBodyBytes failed for " + head + ": " + e, e);
            return 0;
        }
    }

    /** A plaintext request on a TLS-enabled server that must not be served as is. */
    boolean tlsRequiredFor(Request r) { return tls != null && r.tls() == null && cfg.plaintext != PlaintextPolicy.ALLOW; }

    // ---- accepting

    /** A thread the server cannot do without caught this and goes on. Logging it may need memory that is not there. */
    static void survived(String where, Throwable t) {
        try {
            LOG.log(System.Logger.Level.ERROR, "unexpected error in the " + where + ": " + t, t);
        } catch (Throwable ignored) {
            // then without a word
        }
    }

    private void acceptLoop() {
        int next = 0;
        while (!closed) {
            SocketChannel ch = null;
            boolean counted = false;
            try {
                ch = serverChannel.accept();
                if (connections.incrementAndGet() > cfg.maxConnections) {
                    connections.decrementAndGet();
                    rejectedConnections.increment();
                    ch.close();
                    continue;
                }
                counted = true;
                if (cfg.proxyTrusted == null && !admit(ch, ch.getRemoteAddress())) {
                    refuse(ch);
                    continue;
                }
                if (tls == null && cfg.proxyTrusted == null) {                   // the fast path: no sniffing, no header
                    ch.configureBlocking(false);
                    ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
                    loops[Math.floorMod(next++, loops.length)].add(ch);
                } else {
                    SocketChannel accepted = ch;
                    Thread.startVirtualThread(() -> route(accepted, next0()));
                }
            } catch (IOException | RuntimeException | Error e) {
                if (ch != null) closeQuietly(ch);
                if (counted) connectionClosed(ch);
                if (closed || draining && !(e instanceof Error)) return;
                if (e instanceof IOException) LOG.log(System.Logger.Level.WARNING, "accept failed: {0}", e.toString());
                else survived("accept thread", e);
                // out of file descriptors or memory: the next one would fail at once too
                try { Thread.sleep(50); } catch (InterruptedException x) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void refuse(SocketChannel ch) {
        rejectedConnections.increment();
        closeQuietly(ch);
        connectionClosed(ch);
    }

    private final AtomicInteger roundRobin = new AtomicInteger();
    private int next0() { return roundRobin.getAndIncrement(); }

    /**
     * Connections that need a look at their first bytes before they can be served: the PROXY header (if enabled), then protocol sniffing
     * (TLS handshake records start with 0x16, anything else is treated as plaintext HTTP). Runs on a virtual thread, with ONE absolute deadline
     * (the header timeout) for everything read here, so a client cannot keep the connection busy by dripping bytes.
     */
    private void route(SocketChannel ch, int n) {
        TlsConnection secure = null;
        Swept waiting = new Swept() {                                           // nothing was asked yet: there is nothing to wait for at shutdown
            @Override public void sweep(long now) { if (draining) closeQuietly(ch); }
            @Override public void abort() { closeQuietly(ch); }
        };
        swept.add(waiting);
        try {
            if (closed) throw new java.nio.channels.ClosedChannelException();   // close() may have looked through swept before that
            ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
            ch.configureBlocking(true);
            long deadline = System.nanoTime() + cfg.headerTimeoutNanos;
            java.io.InputStream in = new DeadlineInputStream(ch.socket(), deadline);
            SocketAddress peer = ch.getRemoteAddress();
            SocketAddress remote = peer;
            if (cfg.proxyTrusted != null) {
                if (!cfg.proxyTrusted.contains(peer)) {
                    proxyRefused.increment();
                    LOG.log(System.Logger.Level.WARNING, "refusing {0}: PROXY protocol is enabled and this peer is not a trusted proxy", peer);
                    closeQuietly(ch); connectionClosed(ch); return;
                }
                SocketAddress claimed;
                try { claimed = ProxyHeader.read(in); }
                catch (IOException e) {
                    if (!draining) {
                        proxyRefused.increment();
                        LOG.log(System.Logger.Level.WARNING, "refusing {0}: invalid PROXY header: {1}", peer, e.getMessage());
                    }
                    closeQuietly(ch); connectionClosed(ch); return;
                }
                if (claimed != null) {
                    remote = claimed;
                    if (!admit(ch, remote)) { refuse(ch); return; }
                }
            }
            if (tls == null) {                                                  // PROXY protocol only: plaintext straight to a loop
                ch.socket().setSoTimeout(0);
                ch.configureBlocking(false);
                loops[Math.floorMod(n, loops.length)].add(ch, null, remote);
                return;
            }
            int first = in.read();
            if (first < 0) { closeQuietly(ch); connectionClosed(ch); return; }
            ch.socket().setSoTimeout(0);
            if (first == 0x16) {
                secure = new TlsConnection(this, cfg, ch, new byte[]{(byte) first}, remote);
                swept.add(secure);                                              // before the other one goes
            } else {
                ch.configureBlocking(false);
                loops[Math.floorMod(n, loops.length)].add(ch, new byte[]{(byte) first}, remote);
            }
        } catch (IOException | RuntimeException | Error e) {
            closeQuietly(ch);
            connectionClosed(ch);
            return;
        } finally {
            swept.remove(waiting);
        }
        if (secure != null) secure.run();                                     // closes and counts for itself
    }

    /** Every read gets only the time that is left until one absolute deadline. */
    private static final class DeadlineInputStream extends java.io.InputStream {
        private final java.net.Socket socket;
        private final long deadline;
        private final java.io.InputStream in;

        DeadlineInputStream(java.net.Socket socket, long deadline) throws IOException { this.socket = socket; this.deadline = deadline; this.in = socket.getInputStream(); }

        private void arm() throws IOException {
            long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (left <= 0) throw new java.net.SocketTimeoutException("header deadline passed");
            socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, left));
        }
        @Override public int read() throws IOException { arm(); return in.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException { arm(); return in.read(b, off, len); }
    }

    private static void closeQuietly(SocketChannel ch) { try { ch.close(); } catch (IOException ignored) { } }

    /** The HTTP/2 code for one connection: ours, or the replacement the configuration names. */
    Protocol.Session http2(java.io.InputStream in, java.io.OutputStream out, Runnable abort, SocketAddress remote, TlsInfo info)
            throws IOException {
        if (cfg.http2Protocol == null) return new H2Connection(this, cfg, in, out, abort, remote, info);
        return cfg.http2Protocol.serve(new ProtocolHost(this, cfg, in, out, abort, remote, info));
    }

    /**
     * A plaintext connection that opened with the HTTP/2 preface leaves its selector loop and becomes blocking code.
     * {@code read} is what was already taken from the socket.
     */
    void serveHttp2(SocketChannel ch, byte[] read, SocketAddress remote) {
        onItsOwnThread(ch, () -> {
            Swept sweeping = null;
            try {
                ch.configureBlocking(true);
                java.io.InputStream in = new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(read), ch.socket().getInputStream());
                Protocol.Session session = http2(in, ch.socket().getOutputStream(), () -> closeQuietly(ch), remote, null);
                sweeping = Swept.of(session);
                swept.add(sweeping);
                session.run();
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "HTTP/2 connection with {0} ended: {1}", remote, e.toString());
            } finally {
                if (sweeping != null) swept.remove(sweeping);
                closeQuietly(ch);
                try { notifyClosed(remote); } finally { connectionClosed(ch); }
            }
        });
    }

    /** The loop has let go of this connection: if no thread can be had for it, nobody else would close it. */
    private void onItsOwnThread(SocketChannel ch, Runnable work) {
        try {
            Thread.startVirtualThread(work);
        } catch (RuntimeException | Error e) {
            closeQuietly(ch);
            connectionClosed(ch);
            survived("connection", e);
        }
    }

    /** A plaintext connection that upgraded, after it left its selector loop. */
    void serveWebSocket(SocketChannel ch, byte[] head, SocketHandler handler, Request request, WsUpgrade.Accepted accepted, SocketAddress remote) {
        onItsOwnThread(ch, () -> {
            WsSession session = new WsSession(this, cfg, handler, request, accepted, () -> closeQuietly(ch));
            swept.add(session);
            try {
                ch.configureBlocking(true);
                java.io.OutputStream out = ch.socket().getOutputStream();
                out.write(head);
                session.run(ch.socket().getInputStream(), out);
            } catch (IOException | RuntimeException e) {
                LOG.log(System.Logger.Level.DEBUG, "WebSocket with {0} ended: {1}", remote, e.toString());
            } finally {
                swept.remove(session);
                closeQuietly(ch);
                try { notifyClosed(remote); } finally { connectionClosed(ch); }
            }
        });
    }

    // ---- sweeper: absolute deadlines for blocking connections, certificate reload

    private void sweepLoop() {
        long lastReload = System.nanoTime();
        long reloadNanos = tls == null ? 0 : tls.config().reloadInterval.toNanos();
        while (!closed) {
            try { Thread.sleep(250); } catch (InterruptedException e) { return; }
            long now = System.nanoTime();
            try {
                for (Swept c : swept) {
                    try {
                        c.sweep(now);
                    } catch (RuntimeException e) {      // a replacement Protocol must not take every deadline with it
                        LOG.log(System.Logger.Level.WARNING, "sweep failed: " + e, e);
                    }
                }
                if (reloadNanos > 0 && now - lastReload >= reloadNanos) { lastReload = now; tls.reloadIfChanged(); }
            } catch (RuntimeException | Error e) {     // without this thread no TLS or HTTP/2 connection would ever time out
                survived("sweeper", e);
            }
        }
    }

    // ---- listener helpers: an observer can never break the server

    void notifyOpened(SocketAddress remote) {
        if (cfg.listener == null) return;
        try { cfg.listener.connectionOpened(remote); } catch (RuntimeException e) { listenerFailed(e); }
    }
    void notifyClosed(SocketAddress remote) {
        if (cfg.listener == null) return;
        try { cfg.listener.connectionClosed(remote); } catch (RuntimeException e) { listenerFailed(e); }
    }
    void notifyCompleted(Request r, int status, long nanos) {
        try { cfg.listener.requestCompleted(r, status, nanos); } catch (RuntimeException e) { listenerFailed(e); }
    }
    void notifyRejected(SocketAddress remote, ParseException e) {
        if (cfg.listener == null) return;
        try { cfg.listener.requestRejected(remote, e.status, e.getMessage()); } catch (RuntimeException x) { listenerFailed(x); }
    }
    void notifyTimedOut(SocketAddress remote, String phase) {
        if (cfg.listener == null) return;
        try { cfg.listener.timedOut(remote, phase); } catch (RuntimeException e) { listenerFailed(e); }
    }
    private static void listenerFailed(RuntimeException e) {
        LOG.log(System.Logger.Level.WARNING, "ServerListener threw (ignored): " + e, e);
    }

    /**
     * Graceful shutdown: stop accepting, let running requests finish and close idle connections, then force-close what is
     * left after {@link ServerConfig.Builder#shutdownGrace}.
     */
    @Override public void close() {
        if (closed) return;
        draining = true;
        synchronized (eventStreams) { eventStreams.forEach(Thread::interrupt); }
        try { serverChannel.close(); } catch (IOException ignored) { }
        for (EventLoop l : loops) l.wakeup();
        long start = System.nanoTime();
        while (connections.get() > 0 && System.nanoTime() - start < cfg.shutdownGraceNanos) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        closed = true;
        for (Swept c : swept) c.abort();
        for (EventLoop l : loops) l.stop();
        for (Thread t : loopThreads) { try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        sweeper.interrupt();
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
            try { ownedExecutor.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        LOG.log(System.Logger.Level.INFO, "summer-http stopped");
    }
}
