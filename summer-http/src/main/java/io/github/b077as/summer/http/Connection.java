package io.github.b077as.summer.http;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * One client connection. Two kinds of code touch it, and the split is the whole design:
 * <ul>
 *   <li>the <b>loop thread</b> reads bytes, assembles requests (fields marked "loop") and enqueues them;</li>
 *   <li>a <b>handler thread</b> (virtual by default) drains the queue strictly in order, runs the application and writes the response,
 *       parking only when the socket buffer is full.</li>
 * </ul>
 * Idle connections hold no buffer at all: partially received requests spill into a lazily allocated array.
 */
final class Connection {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");
    private static final byte[] NO_BODY = new byte[0];

    private enum State { HEAD, BODY_FIXED, BODY_CHUNKED, CLOSING }

    private record Item(Request request, byte[] errorBytes, boolean closeAfter) {}

    final EventLoop loop;
    final SocketChannel channel;
    final SocketAddress remote;
    private final ServerConfig cfg;
    private final HttpServer server;
    SelectionKey key;

    // ---- loop-thread state
    private byte[] in;                 // spill buffer, only while a request is incomplete
    private int inLen;
    private State state = State.HEAD;
    private ParsedHead head;
    private BodyBuffer body;
    private ChunkedDecoder chunked;
    private long bodyRemaining;
    private long phaseStart;           // nanoTime when the current head/body started arriving; 0 = idle
    private boolean peerClosed;

    // ---- shared state
    private final ConcurrentLinkedQueue<Item> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queued = new AtomicInteger();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Thread writer;
    volatile long lastActive = System.nanoTime();

    Connection(EventLoop loop, SocketChannel channel, SocketAddress remote, ServerConfig cfg, HttpServer server) {
        this.loop = loop; this.channel = channel; this.remote = remote; this.cfg = cfg; this.server = server;
    }

    boolean isClosed() { return closed.get(); }

    /** Loop thread: nothing buffered, nothing running. */
    boolean isIdle() { return state == State.HEAD && inLen == 0 && queued.get() == 0; }

    // =================================================================== loop thread: input

    /** Loop thread: new bytes arrived (they are only valid for the duration of this call). */
    void onData(byte[] data, int off, int end) {
        lastActive = System.nanoTime();
        if (state == State.CLOSING) return;                       // after an error or Connection: close: discard
        try {
            if (inLen == 0) {
                int consumed = process(data, off, end, true);
                if (consumed < end && state != State.CLOSING) stash(data, off + consumed, end);
            } else {
                boolean lf = false;
                for (int i = off; i < end; i++) if (data[i] == '\n') { lf = true; break; }
                stash(data, off, end);
                int consumed = process(in, 0, inLen, lf);
                compact(consumed);
            }
        } catch (ParseException e) {
            fail(e);
        }
    }

    /** Loop thread: the peer closed its sending side. */
    void onPeerClosed() {
        peerClosed = true;
        if (queued.get() == 0) close();
        else key.interestOpsAnd(~SelectionKey.OP_READ);           // finish what is queued, then close (drain does it)
    }

    private int process(byte[] b, int off, int end, boolean mayCompleteHead) throws ParseException {
        int pos = off;
        while (pos < end && state != State.CLOSING) {
            switch (state) {
                case HEAD -> {
                    if (phaseStart == 0) phaseStart = System.nanoTime();
                    if (!mayCompleteHead) return pos - off;
                    ParsedHead h = new ParsedHead();
                    int n = Http1Parser.parseHead(b, pos, end, cfg, h);
                    if (n == 0) {
                        if (end - pos > cfg.maxHeaderBytes + 4) throw new ParseException(431, "request header fields too large");
                        return pos - off;
                    }
                    pos += n;
                    head = h;
                    boolean hasBody = h.chunked || h.contentLength > 0;
                    if (hasBody && h.expectContinue) writeRaw(ResponseWriter.CONTINUE);
                    if (h.chunked) {
                        state = State.BODY_CHUNKED; chunked = new ChunkedDecoder(); body = new BodyBuffer(cfg.maxBodyBytes);
                        phaseStart = System.nanoTime();
                    } else if (h.contentLength > 0) {
                        state = State.BODY_FIXED; bodyRemaining = h.contentLength; body = new BodyBuffer(cfg.maxBodyBytes);
                        phaseStart = System.nanoTime();
                    } else {
                        complete(NO_BODY);
                    }
                }
                case BODY_FIXED -> {
                    int take = (int) Math.min(bodyRemaining, end - pos);
                    body.append(b, pos, take);
                    pos += take;
                    bodyRemaining -= take;
                    if (bodyRemaining == 0) complete(body.toArray());
                }
                case BODY_CHUNKED -> {
                    pos = chunked.decode(b, pos, end, body);
                    if (chunked.done()) complete(body.toArray());
                }
                case CLOSING -> { }
            }
        }
        return pos - off;
    }

    private void complete(byte[] bodyBytes) {
        ParsedHead h = head;
        Request r = new Request(h.method, h.target, h.rawPath, h.rawQuery, h.http10, h.headers, bodyBytes, remote, false);
        head = null; body = null; chunked = null; phaseStart = 0;
        boolean closeAfter = !h.keepAlive;
        state = closeAfter ? State.CLOSING : State.HEAD;
        if (queued.get() >= cfg.maxPipeline) { close(); return; }  // pipeline abuse: a client that queues without reading
        enqueue(new Item(r, null, closeAfter));
        server.requests.increment();
    }

    private void fail(ParseException e) {
        LOG.log(System.Logger.Level.DEBUG, "rejecting request from {0}: {1} ({2})", remote, e.getMessage(), e.status);
        server.parseErrors.increment();
        state = State.CLOSING;
        head = null; body = null; chunked = null; inLen = 0; in = null; phaseStart = 0;
        try { key.interestOpsAnd(~SelectionKey.OP_READ); } catch (RuntimeException ignored) { }   // stop buffering what an attacker sends
        enqueue(new Item(null, ResponseWriter.error(e.status), true));
    }

    private void stash(byte[] src, int off, int end) {
        int n = end - off;
        if (n == 0) return;
        if (inLen + n > cfg.maxHeaderBytes + cfg.maxBodyBytes + 8192) { close(); return; }
        if (in == null) in = new byte[Math.max(512, n * 2)];
        else if (inLen + n > in.length) in = Arrays.copyOf(in, Math.max(in.length * 2, inLen + n));
        System.arraycopy(src, off, in, inLen, n);
        inLen += n;
    }

    private void compact(int consumed) {
        if (consumed >= inLen) { inLen = 0; in = null; return; }
        if (consumed > 0) { System.arraycopy(in, consumed, in, 0, inLen - consumed); inLen -= consumed; }
    }

    /** Loop thread: sweep for timeouts. */
    void checkTimeouts(long now) {
        if (queued.get() > 0 || isClosed()) return;                  // a handler is working: its time is the application's business
        if (state == State.HEAD && inLen == 0 && phaseStart == 0) {
            if (now - lastActive > cfg.idleTimeoutNanos) close();
        } else if (state == State.HEAD) {
            if (phaseStart != 0 && now - phaseStart > cfg.headerTimeoutNanos) timeout();
        } else if (state == State.BODY_FIXED || state == State.BODY_CHUNKED) {
            if (now - phaseStart > cfg.bodyTimeoutNanos) timeout();
        }
    }

    private void timeout() {
        server.timeouts.increment();
        writeRawQuietly(ResponseWriter.error(408));
        close();
    }

    private void writeRaw(byte[] bytes) {
        try { channel.write(ByteBuffer.wrap(bytes)); } catch (IOException e) { close(); }
    }

    private void writeRawQuietly(byte[] bytes) {
        try { channel.write(ByteBuffer.wrap(bytes)); } catch (IOException ignored) { }
    }

    // =================================================================== handler thread: dispatch and output

    private void enqueue(Item item) {
        queue.add(item);
        if (queued.getAndIncrement() == 0) {
            try {
                server.executor.execute(this::drain);
            } catch (RuntimeException rejected) {                    // executor shut down
                close();
            }
        }
    }

    /** Handler thread: runs queued items strictly in arrival order (pipelining stays correct). */
    private void drain() {
        try {
            while (true) {
                Item it = queue.poll();
                if (it != null && !isClosed()) run(it);
                if (queued.decrementAndGet() == 0) break;
            }
            lastActive = System.nanoTime();
            if (peerClosed || server.isDraining()) { if (queued.get() == 0) close(); }
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.DEBUG, "closing connection {0}: {1}", remote, t.toString());
            close();
        }
    }

    private void run(Item it) throws IOException {
        if (it.request == null) {                                    // parser error answer
            try { writeFully(new ByteBuffer[]{ByteBuffer.wrap(it.errorBytes)}); } finally { close(); }
            return;
        }
        Request req = it.request;
        Exchange ex = new Exchange(req);
        Response res = ex.response();
        try {
            server.handler.handle(ex);
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.WARNING, "handler failed for " + req + ": " + t, t);
            res = new Response().status(500).text("Internal Server Error");   // never leaks details
        }
        boolean closeAfter = it.closeAfter || server.isDraining();
        writeFully(ResponseWriter.serialize(res, req.method(), !closeAfter, req.isHttp10()));
        if (closeAfter) close();
    }

    /**
     * Writes everything, parking this (virtual) thread while the socket buffer is full. Registers OP_WRITE only when needed,
     * so the common case of a small response costs one gathering write and no selector interaction.
     */
    private void writeFully(ByteBuffer[] bufs) throws IOException {
        long deadline = System.nanoTime() + cfg.writeTimeoutNanos;
        while (true) {
            if (isClosed()) throw new ClosedChannelException();
            channel.write(bufs);
            if (!bufs[bufs.length - 1].hasRemaining()) return;
            long left = deadline - System.nanoTime();
            if (left <= 0) { server.timeouts.increment(); throw new IOException("write timeout (client is not reading)"); }
            writer = Thread.currentThread();
            key.interestOpsOr(SelectionKey.OP_WRITE);
            loop.wakeup();
            LockSupport.parkNanos(this, left);
            writer = null;
        }
    }

    /** Loop thread: the socket became writable. */
    void onWritable() {
        key.interestOpsAnd(~SelectionKey.OP_WRITE);
        Thread w = writer;
        if (w != null) LockSupport.unpark(w);
    }

    /** Any thread. Idempotent. */
    void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { if (key != null) key.cancel(); } catch (RuntimeException ignored) { }
        try { channel.close(); } catch (IOException ignored) { }
        Thread w = writer;
        if (w != null) LockSupport.unpark(w);
        server.connectionClosed();
    }
}
