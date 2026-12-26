package io.github.b077as.summer.http;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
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
final class Connection implements RequestAssembler.Sink, ResponseSender.Out, BodyStream.Transport {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    private static final int PROGRESS = 16 * 1024;
    /** A streamed body stops the reading while one more read might not fit, and until half of it is gone. */
    private static final int STREAM_FULL = RequestAssembler.STREAM_BUFFER - EventLoop.READ_AT_ONCE;
    private static final int STREAM_ROOM = RequestAssembler.STREAM_BUFFER / 2;
    private static final int AT_ONCE = 256 * 1024;
    private static final long LINGER_NANOS = 2_000_000_000L;

    /** {@code held}: what it has taken from the connection's share. */
    private record Item(Request request, byte[] errorBytes, boolean closeAfter, long held) {}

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

    private volatile boolean peerClosed;
    private int preface;               // loop thread: bytes of the HTTP/2 preface seen at the start, -1 once it is something else

    private volatile ConcurrentLinkedQueue<Item> queue;   // created by the (single) producer, the loop thread, on the first request
    private volatile int queued;
    private volatile int closed;
    private volatile boolean paused;   // not reading: as much is waiting for the handler as may
    private volatile Thread writer;
    private volatile long lingerSince; // nanoTime when the last answer was sent and only the client's close is awaited; 0 = not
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

    /** Loop thread. Nothing once a handler has handed the socket on: reading would then block, and the loop with it. */
    synchronized int read(ByteBuffer buf) throws IOException { return isClosed() ? 0 : channel.read(buf); }

    /** Loop thread: new bytes arrived (they are only valid for the duration of this call). */
    void onData(byte[] data, int off, int end) {
        if (lingerSince != 0) return;                              // the last answer is out: this is the rest of what nobody read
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
        if (full(STREAM_FULL) && !assembler.isClosing()) {
            key.interestOpsAnd(~SelectionKey.OP_READ);
            paused = true;                                         // only now: a handler that sees it switches reading on again
            resume();                                              // the handler may have made room before it could see that
        }
    }

    /** As much is waiting for the handlers as may. {@code stream}: what counts as much in a body that is read as it arrives. */
    private boolean full(int stream) {
        if (queued == 0) return false;
        BodyStream body = assembler.stream();
        return body != null && body.held() > stream || share.held() > cfg.maxBodyBytes;
    }

    /** Reads again if that was stopped and there is room. Any thread. */
    private synchronized void resume() {
        if (!paused || full(STREAM_ROOM)) return;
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
        assembler.abandon(400, "the client closed the connection in the middle of the body");
        if (queued == 0) close();
        else key.interestOpsAnd(~SelectionKey.OP_READ);           // finish what is queued, then close (drain does it)
    }

    @Override public void request(Request r, boolean closeAfter) {
        if (queued >= cfg.maxPipeline) { close(); return; }        // pipeline abuse: a client that queues without reading
        long head = queued == 0 ? 0 : headSize(r);                 // a connection may have many of these waiting
        if (head > 0 && !share.take(head)) {
            assembler.stop();
            share.free(r.counted());
            rejected(new ParseException(503, "too much request data in memory"));
            return;
        }
        enqueue(new Item(r, null, closeAfter, head + r.counted()));
        server.requests.increment();
    }

    /** About what the head of a request takes on the heap. */
    private static long headSize(Request r) {
        long size = 512 + r.target().length();
        Headers h = r.headers();
        for (int i = 0; i < h.size(); i++) size += 96 + h.nameAt(i).length() + h.valueAt(i).length();
        return size;
    }

    @Override public void rejected(ParseException e) {
        LOG.log(System.Logger.Level.DEBUG, "rejecting request from {0}: {1} ({2})", remote(), e.getMessage(), e.status);
        server.parseErrors.increment();
        server.notifyRejected(remote(), e);
        try { key.interestOpsAnd(~SelectionKey.OP_READ); } catch (RuntimeException ignored) { }   // stop buffering what an attacker sends
        enqueue(new Item(null, ResponseWriter.error(e.status), true, 0));
    }

    /**
     * Only when no handler is at work, or it would land in the middle of an earlier response. A client that gets none sends
     * the body anyway after a while (RFC 9110, 10.1.1).
     */
    @Override public void sendContinue() { if (queued == 0) writeRaw(ResponseWriter.CONTINUE); }

    @Override public void overflow() { close(); }

    // ---- a body that is read while it arrives

    @Override public long streamLimit(Request head) { return server.streamLimit(head); }

    @Override public BodyStream.Transport transport() { return this; }

    @Override public void bodyFailed() {
        server.parseErrors.increment();
        key.interestOpsAnd(~SelectionKey.OP_READ);
    }

    /** Handler thread, from here on: it has the connection's output to itself until it returns. */
    @Override public void askForBody() throws IOException { write(new ByteBuffer[]{ByteBuffer.wrap(ResponseWriter.CONTINUE)}); }

    @Override public void taken(int n) { if (paused) resume(); }

    @Override public boolean pull() {
        if (loop.isCurrentThread()) throw new IllegalStateException("a handler that runs on the selector thread cannot wait for the body: that thread reads it");
        return false;
    }

    @Override public void timedOut() {
        server.timeouts.increment();
        server.notifyTimedOut(remote(), "body");
    }

    /** Loop thread: sweep for timeouts. */
    void checkTimeouts(long now) {
        if (isClosed()) return;
        if (lingerSince != 0) {
            if (server.isDraining() || now - lingerSince > LINGER_NANOS) close();
            return;
        }
        if (paused || assembler.stream() != null) return;            // a streamed body keeps its own time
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
            enqueue(new Item(null, ResponseWriter.error(408), true, 0));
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
                if (it != null && !isClosed() && lingerSince == 0) {
                    boolean ours = share.handOver(it.held);
                    if (paused) resume();
                    try {
                        run(it);
                    } finally {
                        if (ours) server.memory.free(it.held);
                    }
                }
                lastActive = System.nanoTime();                      // first: once nothing is queued, the sweep looks at it
                if (QUEUED.decrementAndGet(this) == 0) break;
            }
            if (paused) resume();
            if (peerClosed || server.isDraining()) { if (queued == 0) close(); }
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.DEBUG, "closing connection {0}: {1}", remote(), t.toString());
            close();
        }
    }

    private void run(Item it) throws IOException {
        if (it.request == null) {                                    // parser error answer
            write(new ByteBuffer[]{ByteBuffer.wrap(it.errorBytes)});
            linger();
            return;
        }
        BodyStream body = it.request.stream;
        boolean last;
        try {
            last = server.sender.handle(it.request, it.closeAfter, this);
        } finally {
            if (body != null) body.release();
        }
        if (!last) return;
        if (body == null) close();
        else linger();                                               // the client may still be sending
    }

    /**
     * Says that this was the last answer, and reads on for a moment. Closing while the client still sends would reset the
     * connection, and a client busy uploading would see that instead of the 413.
     */
    private void linger() throws IOException {
        channel.shutdownOutput();
        lingerSince = System.nanoTime();
        paused = false;
        key.interestOpsOr(SelectionKey.OP_READ);
        loop.wakeup();
    }

    // ---- ResponseSender.Out

    /**
     * Writes everything, parking this (virtual) thread while the socket buffer is full. Registers OP_WRITE only when needed,
     * so the common case of a small response costs one gathering write and no selector interaction.
     */
    @Override public void write(ByteBuffer[] bufs) throws IOException {
        long moved = 0, deadline = System.nanoTime() + cfg.writeTimeoutNanos;
        while (true) {
            if (isClosed()) throw new ClosedChannelException();
            long n = writeSome(bufs);
            if (!bufs[bufs.length - 1].hasRemaining()) return;
            if (n > 0) { moved += n; continue; }
            if (moved >= PROGRESS && !loop.isCurrentThread()) { moved = 0; deadline = System.nanoTime() + cfg.writeTimeoutNanos; }
            awaitWritable(deadline);
        }
    }

    /**
     * Not everything at once: the JDK copies all it is given, whether the socket takes it or not, so a large body would be
     * copied again for every piece that a slow client reads.
     */
    private long writeSome(ByteBuffer[] bufs) throws IOException {
        int room = AT_ONCE;
        for (int i = 0; i < bufs.length; i++) {
            ByteBuffer b = bufs[i];
            if (b.remaining() > room) {
                int end = b.limit();
                b.limit(b.position() + room);
                try { return channel.write(bufs, 0, i + 1); } finally { b.limit(end); }
            }
            room -= b.remaining();
        }
        return channel.write(bufs);
    }

    /** Handler thread: the socket leaves the selector loop and becomes blocking code on a thread of its own. */
    @Override public void upgrade(byte[] head, SocketHandler handler, Request request, WsUpgrade.Accepted accepted) {
        SocketAddress peer = remote();
        synchronized (this) {                // not while the loop reads
            CLOSED.set(this, 1);             // as far as the loop goes; the socket lives on
        }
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
                if (pos - mark >= PROGRESS && !loop.isCurrentThread()) { mark = pos; deadline = System.nanoTime() + cfg.writeTimeoutNanos; }
                continue;
            }
            if (fc.size() < size) throw new IOException("file shrank while being sent");
            awaitWritable(deadline);
        }
    }

    private void awaitWritable(long deadline) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            server.timeouts.increment();
            // half a response is out: nothing may follow it, whatever a BodyWriter does with the exception
            try { server.notifyTimedOut(remote(), "write"); } finally { close(); }
            throw new IOException("write timeout (client is not reading)");
        }
        if (loop.isCurrentThread()) {        // an inline handler: the loop cannot tell itself that the socket is writable
            try (Selector own = Selector.open()) {
                channel.register(own, SelectionKey.OP_WRITE);
                own.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(left)));
            }
            return;
        }
        boolean interrupted = Thread.interrupted();      // with that set, parking returns at once, over and over
        writer = Thread.currentThread();
        key.interestOpsOr(SelectionKey.OP_WRITE);
        loop.wakeup();
        LockSupport.parkNanos(this, left);
        writer = null;
        if (interrupted) Thread.currentThread().interrupt();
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
        assembler.abandon(400, "the connection was closed in the middle of the body");
        share.close();
        try { if (key != null) key.cancel(); } catch (RuntimeException ignored) { }
        try { channel.close(); } catch (IOException ignored) { }
        Thread w = writer;
        if (w != null) LockSupport.unpark(w);
        try { server.notifyClosed(remote); } finally { server.connectionClosed(channel); }
    }
}
