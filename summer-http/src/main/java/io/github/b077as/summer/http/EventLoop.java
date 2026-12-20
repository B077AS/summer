package io.github.b077as.summer.http;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Iterator;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** One selector thread. Owns its connections' sockets; shares one read buffer between all of them (idle connections cost no buffer). */
final class EventLoop implements Runnable {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    private final Selector selector;
    private record Incoming(SocketChannel channel, byte[] firstBytes, java.net.SocketAddress remote) { }

    private final Queue<Incoming> inbox = new ConcurrentLinkedQueue<>();
    private final byte[] readArray = new byte[32 * 1024];
    private final ByteBuffer readBuf = ByteBuffer.wrap(readArray);
    private final ServerConfig cfg;
    private final HttpServer server;
    private volatile boolean stopped;
    private long lastSweep = System.nanoTime();

    EventLoop(ServerConfig cfg, HttpServer server) throws IOException {
        this.cfg = cfg; this.server = server;
        this.selector = Selector.open();
    }

    void add(SocketChannel ch) { add(ch, null, null); }

    /** {@code firstBytes} were already read from the socket (protocol sniffing) and are fed to the connection first. */
    void add(SocketChannel ch, byte[] firstBytes, java.net.SocketAddress remote) { inbox.add(new Incoming(ch, firstBytes, remote)); selector.wakeup(); }
    void wakeup() { selector.wakeup(); }
    void stop() { stopped = true; selector.wakeup(); }

    @Override public void run() {
        try {
            while (!stopped) {
                selector.select(server.isDraining() ? 100 : 1000);
                Incoming in;
                while ((in = inbox.poll()) != null) register(in);
                Iterator<SelectionKey> it = selector.selectedKeys().iterator();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    Connection c = (Connection) k.attachment();
                    try {
                        if (!k.isValid()) continue;
                        if (k.isReadable()) onReadable(c);
                        if (k.isValid() && k.isWritable()) c.onWritable();
                    } catch (CancelledKeyException ignored) {
                    } catch (IOException e) {
                        c.close();
                    } catch (RuntimeException e) {                      // a bug must cost one connection, never the loop
                        LOG.log(System.Logger.Level.ERROR, "unexpected error on " + c.remote(), e);
                        c.close();
                    }
                }
                long now = System.nanoTime();
                if (now - lastSweep > (server.isDraining() ? 50_000_000L : 1_000_000_000L)) { lastSweep = now; sweep(now); }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "event loop died", e);
        } finally {
            for (SelectionKey k : selector.keys()) { Object a = k.attachment(); if (a instanceof Connection c) c.close(); }
            try { selector.close(); } catch (IOException ignored) { }
        }
    }

    private void register(Incoming in) {
        SocketChannel ch = in.channel();
        try {
            Connection c = new Connection(this, ch, cfg, server, in.remote());
            c.key = ch.register(selector, SelectionKey.OP_READ, c);
            if (cfg.listener != null) server.notifyOpened(c.remote());
            if (in.firstBytes() != null && in.firstBytes().length > 0) c.onData(in.firstBytes(), 0, in.firstBytes().length);
        } catch (IOException | RuntimeException e) {
            try { ch.close(); } catch (IOException ignored) { }
            server.connectionClosed();
        }
    }

    private void onReadable(Connection c) throws IOException {
        readBuf.clear();
        int n = c.channel.read(readBuf);
        if (n < 0) { c.onPeerClosed(); return; }
        if (n > 0) c.onData(readArray, 0, n);
    }

    private void sweep(long now) {
        for (SelectionKey k : selector.keys()) {
            if (!(k.attachment() instanceof Connection c)) continue;
            if (server.isDraining() && c.isIdle()) c.close();
            else c.checkTimeouts(now);
        }
    }
}
