package io.github.b077as.summer.http;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.locks.LockSupport;

/**
 * One plaintext client connection on a selector loop. Two kinds of code touch it, and the split is the whole design:
 * <ul>
 *   <li>the <b>loop thread</b> reads bytes and feeds the {@link RequestAssembler}, which enqueues finished requests;</li>
 *   <li>a <b>handler thread</b> (virtual by default) drains the queue strictly in order, runs the application and writes the response,
 *       parking only when the socket buffer is full.</li>
 * </ul>
 * Idle connections stay small on purpose: no read buffer, no queue until the first request, no remote-address object until somebody asks.
 */
final class Connection implements RequestAssembler.Sink, ResponseSender.Out {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    private static final int PROGRESS = 16 * 1024;

    private record Item(Request request, byte[] errorBytes, boolean closeAfter) {}

    private static final AtomicIntegerFieldUpdater<Connection> QUEUED = AtomicIntegerFieldUpdater.newUpdater(Connection.class, "queued");
    private static final AtomicIntegerFieldUpdater<Connection> CLOSED = AtomicIntegerFieldUpdater.newUpdater(Connection.class, "closed");

    final EventLoop loop;
    final SocketChannel channel;
    private final ServerConfig cfg;
    private final HttpServer server;
    private final RequestAssembler assembler;
    private final RequestMemory.Share share;
    SelectionKey key;
    private volatile SocketAddress remote;

    private boolean peerClosed;        // loop thread
    private int preface;               // loop thread: bytes of the HTTP/2 preface seen at the start, -1 once it is something else

    private volatile ConcurrentLinkedQueue<Item> queue;   // created by the (single) producer, the loop thread, on the first request
    private volatile int queued;
    private volatile int closed;
    private volatile boolean paused;   // not reading: as much is waiting for the handler as may
    private volatile Thread writer;
    volatile long lastActive = System.nanoTime();

    /** {@code remoteOverride}: the client address announced by a PROXY header, or null to use the TCP peer. */
    Connection(EventLoop loop, SocketChannel channel, ServerConfig cfg, HttpServer server, SocketAddress remoteOverride) {
        this.loop = loop; this.channel = channel; this.cfg = cfg; this.server = server; this.remote = remoteOverride;
        this.share = new RequestMemory.Share(server.memory);
        this.assembler = new RequestAssembler(cfg, this, this::remote, null, share);
        this.preface = cfg.http2 ? 0 : -1;
    }

    /** Peer address, resolved on first use (an idle connection never pays for it unless a listener wants it). */
    SocketAddress remote() {
        SocketAddress r = remote;
        if (r == null) {
            try { r = channel.getRemoteAddress(); } catch (IOException e) { return null; }
            remote = r;
        }
        return r;
    }

    boolean isClosed() { return closed != 0; }

    /** Loop thread: nothing buffered, nothing running. */
    boolean isIdle() { return assembler.isIdle() && queued == 0; }

    // =================================================================== loop thread: input

    /** Loop thread: new bytes arrived (they are only valid for the duration of this call). */
    void onData(byte[] data, int off, int end) {
        lastActive = System.nanoTime();
        if (preface >= 0) {
            int before = preface;
            int i = off;
            while (i < end && preface < 4 && data[i] == H2Connection.PREFACE[preface]) { i++; preface++; }
            if (preface == 4) {                                    // "PRI " is no method we know: this is HTTP/2
                handOver(data, off, end, before);
                return;
            }
            if (i < end) preface = -1;
        }
        assembler.onData(data, off, end);
        if (queued > 0 && share.held() > cfg.maxBodyBytes && !assembler.isClosing()) {
            paused = true;
            key.interestOpsAnd(~SelectionKey.OP_READ);
            if (queued == 0) resume();                             // the handler was done before it could see that
        }
    }

    /** Reads again if that was stopped and there is room. Any thread. */
    private void resume() {
        if (!paused || queued > 0 && share.held() > cfg.maxBodyBytes) return;
        assembler.restartClock();
        paused = false;
        try { key.interestOpsOr(SelectionKey.OP_READ); } catch (CancelledKeyException gone) { return; }
        loop.wakeup();
    }

    /** Loop thread: gives the socket to the HTTP/2 code. {@code before} preface bytes came in earlier calls. */
    private void handOver(byte[] data, int off, int end, int before) {
        byte[] read = java.util.Arrays.copyOf(H2Connection.PREFACE, before + end - off);
        System.arraycopy(data, off, read, before, end - off);
        SocketAddress peer = remote();
        CLOSED.set(this, 1);                 // as far as the loop goes; the socket lives on
        share.close();
        key.cancel();
        loop.wakeup();
        server.serveHttp2(channel, read, peer);
    }

    /** Loop thread: the peer closed its sending side. */
    void onPeerClosed() {
        peerClosed = true;
        if (queued == 0) close();
        else key.interestOpsAnd(~SelectionKey.OP_READ);           // finish what is queued, then close (drain does it)
    }

    @Override public void request(Request r, boolean closeAfter) {
        if (queued >= cfg.maxPipeline) { close(); return; }        // pipeline abuse: a client that queues without reading
        enqueue(new Item(r, null, closeAfter));
        server.requests.increment();
    }

    @Override public void rejected(ParseException e) {
        LOG.log(System.Logger.Level.DEBUG, "rejecting request from {0}: {1} ({2})", remote(), e.getMessage(), e.status);
        server.parseErrors.increment();
        server.notifyRejected(remote(), e);
        try { key.interestOpsAnd(~SelectionKey.OP_READ); } catch (RuntimeException ignored) { }   // stop buffering what an attacker sends
        enqueue(new Item(null, ResponseWriter.error(e.status), true));
    }

    /**
     * Only when no handler is at work, or it would land in the middle of an earlier response. A client that gets none sends
     * the body anyway after a while (RFC 9110, 10.1.1).
     */
    @Override public void sendContinue() { if (queued == 0) writeRaw(ResponseWriter.CONTINUE); }

    @Override public void overflow() { close(); }

    /** Loop thread: sweep for timeouts. */
    void checkTimeouts(long now) {
        if (isClosed() || paused) return;
        // while a handler works its time is the application's business, but not that of a next request that is only half here
        switch (assembler.waiting()) {
            case IDLE -> { if (queued == 0 && now - lastActive > cfg.idleTimeoutNanos) close(); }
            case HEAD -> { long s = assembler.phaseStartNanos(); if (s != 0 && now - s > cfg.headerTimeoutNanos) timeout("header"); }
            case BODY -> { if (now - assembler.phaseStartNanos() > cfg.bodyTimeoutNanos) timeout("body"); }
            case CLOSED -> { }
        }
    }

    private void timeout(String phase) {
        server.timeouts.increment();
        server.notifyTimedOut(remote(), phase);
        if (queued > 0) {                                            // in its turn, after the responses that are still due
            assembler.stop();
            key.interestOpsAnd(~SelectionKey.OP_READ);
            enqueue(new Item(null, ResponseWriter.error(408), true));
            return;
        }
        writeRawQuietly(ResponseWriter.error(408));
        close();
    }

    private void writeRaw(byte[] bytes) {
        // the socket takes these few bytes, unless the client has stopped reading: then half of them would be worse than none
        try { if (channel.write(ByteBuffer.wrap(bytes)) < bytes.length) close(); } catch (IOException e) { close(); }
    }

    private void writeRawQuietly(byte[] bytes) {
        try { channel.write(ByteBuffer.wrap(bytes)); } catch (IOException ignored) { }
    }

    // =================================================================== handler thread: dispatch and output

    private void enqueue(Item item) {
        ConcurrentLinkedQueue<Item> q = queue;
        if (q == null) queue = q = new ConcurrentLinkedQueue<>();    // only the loop thread produces, so this is race free
        q.add(item);
        if (QUEUED.getAndIncrement(this) == 0) {
            try {
                server.executor.execute(this::drain);
            } catch (RuntimeException | Error rejected) {            // executor shut down, or no thread to be had
                close();
            }
        }
    }

    /** Handler thread: runs queued items strictly in arrival order (pipelining stays correct). */
    private void drain() {
        try {
            while (true) {
                Item it = queue.poll();
                if (it != null && !isClosed()) {
                    long body = it.request == null ? 0 : it.request.body().length;
                    boolean ours = share.handOver(body);
                    if (paused) resume();
                    try {
                        run(it);
                    } finally {
                        if (ours) server.memory.free(body);
                    }
                }
                if (QUEUED.decrementAndGet(this) == 0) break;
            }
            if (paused) resume();
            lastActive = System.nanoTime();
            if (peerClosed || server.isDraining()) { if (queued == 0) close(); }
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.DEBUG, "closing connection {0}: {1}", remote(), t.toString());
            close();
        }
    }

    private void run(Item it) throws IOException {
        if (it.request == null) {                                    // parser error answer
            try { write(new ByteBuffer[]{ByteBuffer.wrap(it.errorBytes)}); } finally { close(); }
            return;
        }
        if (server.sender.handle(it.request, it.closeAfter, this)) close();
    }

    // ---- ResponseSender.Out

    /**
     * Writes everything, parking this (virtual) thread while the socket buffer is full. Registers OP_WRITE only when needed,
     * so the common case of a small response costs one gathering write and no selector interaction.
     */
    @Override public void write(ByteBuffer[] bufs) throws IOException {
        long deadline = System.nanoTime() + cfg.writeTimeoutNanos;
        while (true) {
            if (isClosed()) throw new ClosedChannelException();
            channel.write(bufs);
            if (!bufs[bufs.length - 1].hasRemaining()) return;
            awaitWritable(deadline);
        }
    }

    /** Handler thread: the socket leaves the selector loop and becomes blocking code on a thread of its own. */
    @Override public void upgrade(byte[] head, SocketHandler handler, Request request, WsUpgrade.Accepted accepted) {
        SocketAddress peer = remote();
        CLOSED.set(this, 1);                 // as far as the loop goes; the socket lives on
        share.close();
        key.cancel();                        // before the 101 leaves: the client sends nothing until it has that
        loop.wakeup();
        server.serveWebSocket(channel, head, handler, request, accepted, peer);
    }

    @Override public void transferFile(FileChannel fc, long size) throws IOException {
        long pos = 0, mark = 0, deadline = System.nanoTime() + cfg.writeTimeoutNanos;
        while (pos < size) {
            long n = fc.transferTo(pos, size - pos, channel);
            if (n > 0) {
                pos += n;
                // more time for real progress only, not for a client that takes a few bytes now and then
                if (pos - mark >= PROGRESS) { mark = pos; deadline = System.nanoTime() + cfg.writeTimeoutNanos; }
                continue;
            }
            if (fc.size() < size) throw new IOException("file shrank while being sent");
            awaitWritable(deadline);
        }
    }

    private void awaitWritable(long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) { server.timeouts.increment(); server.notifyTimedOut(remote(), "write"); throw new IOException("write timeout (client is not reading)"); }
        writer = Thread.currentThread();
        key.interestOpsOr(SelectionKey.OP_WRITE);
        loop.wakeup();
        LockSupport.parkNanos(this, left);
        writer = null;
        if (isClosed()) throw new ClosedChannelException();
    }

    /** Loop thread: the socket became writable. */
    void onWritable() {
        key.interestOpsAnd(~SelectionKey.OP_WRITE);
        Thread w = writer;
        if (w != null) LockSupport.unpark(w);
    }

    /** Any thread. Idempotent. */
    void close() {
        if (!CLOSED.compareAndSet(this, 0, 1)) return;
        share.close();
        try { if (key != null) key.cancel(); } catch (RuntimeException ignored) { }
        try { channel.close(); } catch (IOException ignored) { }
        Thread w = writer;
        if (w != null) LockSupport.unpark(w);
        server.notifyClosed(remote);
        server.connectionClosed();
    }
}
