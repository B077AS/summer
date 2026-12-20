package io.github.b077as.summer.http;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.StandardSocketOptions;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * The HTTP/1.1 server: selector loops do the I/O and the parsing, the {@link Handler} runs on a virtual thread
 * (a virtual thread per connection instead cost more CPU per request and about ten times the memory of an idle connection).
 *
 * <pre>{@code
 * try (HttpServer s = HttpServer.start(ServerConfig.builder().port(8080).build(), x -> x.response().text("hi"))) { ... }
 * }</pre>
 */
public final class HttpServer implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    final Handler handler;
    final Executor executor;
    private final ServerConfig cfg;
    private final ExecutorService ownedExecutor;
    private final ServerSocketChannel serverChannel;
    private final EventLoop[] loops;
    private final Thread[] loopThreads;
    private final Thread acceptor;
    private final AtomicInteger connections = new AtomicInteger();
    private volatile boolean draining;
    private volatile boolean closed;

    final LongAdder requests = new LongAdder();
    final LongAdder parseErrors = new LongAdder();
    final LongAdder timeouts = new LongAdder();
    private final LongAdder rejectedConnections = new LongAdder();

    private HttpServer(ServerConfig cfg, Handler handler) throws IOException {
        this.cfg = cfg;
        this.handler = handler;
        if (cfg.executor == null) { ownedExecutor = Executors.newVirtualThreadPerTaskExecutor(); executor = ownedExecutor; }
        else { ownedExecutor = null; executor = cfg.executor; }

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
        for (int i = 0; i < loops.length; i++) {
            loops[i] = new EventLoop(cfg, this);
            loopThreads[i] = Thread.ofPlatform().name("summer-http-loop-" + i).daemon(true).start(loops[i]);
        }
        acceptor = Thread.ofPlatform().name("summer-http-accept").daemon(true).start(this::acceptLoop);
        LOG.log(System.Logger.Level.INFO, "summer-http listening on port {0} ({1} loops)", port(), loops.length);
    }

    public static HttpServer start(ServerConfig config, Handler handler) throws IOException {
        if (config == null || handler == null) throw new NullPointerException();
        return new HttpServer(config, handler);
    }

    /** The bound port (useful when configured with port 0). */
    public int port() { return ((InetSocketAddress) serverLocalAddress()).getPort(); }

    private java.net.SocketAddress serverLocalAddress() {
        try { return serverChannel.getLocalAddress(); } catch (IOException e) { throw new IllegalStateException(e); }
    }

    public int activeConnections() { return connections.get(); }
    public long requestsServed() { return requests.sum(); }
    public long rejectedRequests() { return parseErrors.sum(); }
    public long timeouts() { return timeouts.sum(); }
    public long refusedConnections() { return rejectedConnections.sum(); }

    boolean isDraining() { return draining; }
    void connectionClosed() { connections.decrementAndGet(); }

    private void acceptLoop() {
        int next = 0;
        while (!closed) {
            try {
                SocketChannel ch = serverChannel.accept();
                if (connections.incrementAndGet() > cfg.maxConnections) {
                    connections.decrementAndGet();
                    rejectedConnections.increment();
                    ch.close();
                    continue;
                }
                ch.configureBlocking(false);
                ch.setOption(StandardSocketOptions.TCP_NODELAY, true);
                loops[next++ % loops.length].add(ch);
            } catch (IOException e) {
                if (closed || draining) return;
                LOG.log(System.Logger.Level.WARNING, "accept failed: {0}", e.toString());
            }
        }
    }

    /**
     * Graceful shutdown: stop accepting, let running requests finish and close idle connections, then force-close what is
     * left after {@link ServerConfig.Builder#shutdownGrace}.
     */
    @Override public void close() {
        if (closed) return;
        draining = true;
        try { serverChannel.close(); } catch (IOException ignored) { }
        for (EventLoop l : loops) l.wakeup();
        long deadline = System.nanoTime() + cfg.shutdownGrace.toNanos();
        while (connections.get() > 0 && System.nanoTime() < deadline) {
            try { Thread.sleep(20); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        closed = true;
        for (EventLoop l : loops) l.stop();
        for (Thread t : loopThreads) { try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
            try { ownedExecutor.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        LOG.log(System.Logger.Level.INFO, "summer-http stopped ({0} requests served)", requests.sum());
    }
}
