package io.github.b077as.summer.http;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * One WebSocket: the connection's virtual thread reads and calls the application, a second one writes what is queued.
 */
final class WsSession implements WebSocket, Swept {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    static final int CONTINUATION = 0x0;
    static final int TEXT = 0x1;
    static final int BINARY = 0x2;
    static final int CLOSE = 0x8;
    static final int PING = 0x9;
    static final int PONG = 0xa;
    private static final int MAX_EMPTY_FRAGMENTS = 100;
    private static final int KEPT_BUFFER = 8 * 1024;          // what a quiet socket may hold on to between messages
    private static final byte[] TAIL = {0, 0, (byte) 0xff, (byte) 0xff};

    /** A rule of the protocol or a limit was broken: close with this code. */
    private static final class Violation extends Exception {
        private static final long serialVersionUID = 1L;
        final int code;

        Violation(int code, String reason) {
            super(reason, null, false, false);
            this.code = code;
        }
    }

    private final HttpServer server;
    private final ServerConfig cfg;
    private final SocketHandler handler;
    private final Request request;
    private final int maxMessageBytes;
    private final String protocol;
    private final Runnable abort;
    private final Deflater deflater;              // null without permessage-deflate
    private final Inflater inflater;
    private final RequestMemory.Share share;      // of what arrives: the message being collected, and the one being handled

    private final LostWakeups wakeups = new LostWakeups();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition queuedSomething = lock.newCondition();
    private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
    private long queuedBytes;                     // guarded by lock
    private boolean closeQueued;                  // guarded by lock
    private boolean finished;                     // guarded by lock

    private volatile boolean dead;
    private volatile long writeStart;
    private volatile long closingSince;           // since close() was called; once our close frame is written, since then
    private volatile boolean goodbyeSent;
    private volatile long lastHeard = System.nanoTime();
    private volatile long messageSince;           // a frame or a fragmented message is arriving
    private volatile boolean pinged;
    private volatile boolean inHandler;

    private byte[] message = new byte[0];         // reader thread
    private int length;
    private int kind;                             // TEXT or BINARY while a message is being collected, else 0
    private boolean compressed;
    private int emptyFragments;
    private CharsetDecoder utf8;
    private final CharBuffer scratch = CharBuffer.allocate(1024);
    private int validated;

    WsSession(HttpServer server, ServerConfig cfg, SocketHandler handler, Request request, WsUpgrade.Accepted accepted, Runnable abort) {
        this.server = server;
        this.cfg = cfg;
        this.handler = handler;
        this.request = request;
        int own = handler.maxMessageBytes();
        this.maxMessageBytes = own == 0 ? cfg.maxMessageBytes : own;
        this.protocol = accepted.protocol();
        this.abort = abort;
        this.share = new RequestMemory.Share(server == null ? null : server.memory);       // null when the frames alone are tested
        this.deflater = accepted.deflate() ? new Deflater(Deflater.DEFAULT_COMPRESSION, true) : null;
        this.inflater = accepted.deflate() ? new Inflater(true) : null;
    }

    @Override public Request request() { return request; }

    @Override public String protocol() { return protocol; }

    @Override public boolean isOpen() {
        lock.lock();
        try {
            return !closeQueued && !dead;
        } finally {
            lock.unlock();
        }
    }

    // ---- the life of the socket

    /** Serves the socket until it ends. The caller closes the connection afterwards. */
    void run(InputStream raw, OutputStream out) {
        wakeups.readingThread();
        InputStream in = new BufferedInputStream(raw, 8192);
        Thread writer = Thread.startVirtualThread(() -> write(out));
        int code = 1006;
        String reason = "";
        try {
            call(() -> handler.open(this));
            while (true) {
                Object[] closed = frame(in);
                if (closed != null) {
                    code = (Integer) closed[0];
                    reason = (String) closed[1];
                    close(code == 1005 ? 1000 : code, "");
                    break;
                }
            }
        } catch (Violation v) {
            code = v.code;
            reason = v.getMessage();
            close(v.code, v.getMessage());
            discard(in);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.DEBUG, "WebSocket {0} ended: {1}", request.rawPath(), e.toString());
        } finally {
            lock.lock();
            try {
                finished = true;
                queuedSomething.signalAll();
            } finally {
                lock.unlock();
            }
            try {
                writer.join();                         // the close frame has to leave before the socket does
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            dead = true;
            share.close();
            if (deflater != null) {
                lock.lock();
                try {
                    deflater.end();
                } finally {
                    lock.unlock();
                }
                inflater.end();
            }
            try {
                handler.closed(this, code, reason);
            } catch (Exception e) {
                LOG.log(System.Logger.Level.WARNING, "closed() failed for " + request.rawPath(), e);
            }
        }
    }

    @FunctionalInterface
    private interface Callback {
        void run() throws Exception;
    }

    private void call(Callback callback) {
        inHandler = true;
        try {
            callback.run();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "WebSocket handler failed for " + request.rawPath(), e);
            close(1011, "");
        } finally {
            inHandler = false;
            lastHeard = System.nanoTime();
        }
    }

    // ---- reading

    /** Reads one frame. @return code and reason if it was the client's close frame, else null */
    private Object[] frame(InputStream in) throws IOException, Violation {
        int b0 = in.read();
        if (b0 < 0) throw new EOFException("closed without a close frame");
        if (messageSince == 0) messageSince = System.nanoTime();
        int b1 = one(in);
        boolean fin = (b0 & 0x80) != 0;
        boolean rsv1 = (b0 & 0x40) != 0;
        int opcode = b0 & 0x0f;
        if ((b0 & 0x30) != 0) throw new Violation(1002, "reserved bits");
        if (rsv1 && (inflater == null || opcode != TEXT && opcode != BINARY)) throw new Violation(1002, "reserved bits");
        if ((b1 & 0x80) == 0) throw new Violation(1002, "a client must mask");
        long size = b1 & 0x7f;
        if (size == 126) {
            size = (long) one(in) << 8 | one(in);
            if (size < 126) throw new Violation(1002, "length not in its shortest form");
        } else if (size == 127) {
            size = 0;
            for (int i = 0; i < 8; i++) size = size << 8 | one(in);
            if (size >= 0 && size < 65536) throw new Violation(1002, "length not in its shortest form");
        }
        boolean control = opcode >= 8;
        if (control && (!fin || size > 125)) throw new Violation(1002, "control frames are short and whole");
        if (size < 0 || !control && size > maxMessageBytes - length) throw new Violation(1009, "message too large");
        byte[] mask = exactly(in, 4);
        lastHeard = System.nanoTime();
        pinged = false;
        if (control) {
            byte[] payload = exactly(in, (int) size);
            unmask(payload, 0, payload.length, mask);
            if (kind == 0) messageSince = 0;
            return control(opcode, payload);
        }
        if (opcode == TEXT || opcode == BINARY) {
            if (kind != 0) throw new Violation(1002, "a new message inside a message");
            kind = opcode;
            compressed = rsv1;
            if (opcode == TEXT) {
                utf8 = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT);
                validated = 0;
            }
        } else if (opcode == CONTINUATION) {
            if (kind == 0) throw new Violation(1002, "nothing to continue");
        } else {
            throw new Violation(1002, "unknown opcode");
        }
        if (size == 0 && !fin && ++emptyFragments > MAX_EMPTY_FRAGMENTS) throw new Violation(1008, "too many empty fragments");
        // grows with what arrives, not with what was announced
        for (int left = (int) size, at = 0; left > 0; ) {
            if (length == message.length) {
                int longer = Math.max(1024, Math.min(maxMessageBytes, message.length * 2 + Math.min(left, 65536)));
                take(longer - message.length);
                message = Arrays.copyOf(message, longer);
            }
            int n = in.read(message, length, Math.min(left, message.length - length));
            if (n < 0) throw new EOFException("closed inside a frame");
            for (int i = 0; i < n; i++) message[length + i] ^= mask[(at + i) & 3];
            length += n;
            at += n;
            left -= n;
            if (kind == TEXT && !compressed) checkText(message, length, false);      // fail at the first bad byte
        }
        if (kind == TEXT && !compressed) checkText(message, length, fin);
        if (fin) deliver();
        return null;
    }

    private Object[] control(int opcode, byte[] payload) throws Violation {
        switch (opcode) {
            case PING -> enqueue(frameOf(PONG, payload, false), false);
            case PONG -> { }
            case CLOSE -> {
                if (payload.length == 0) return new Object[] {1005, ""};
                if (payload.length == 1) throw new Violation(1002, "half a close code");
                int code = (payload[0] & 0xff) << 8 | payload[1] & 0xff;
                if (!validCode(code)) throw new Violation(1002, "invalid close code");
                try {
                    String reason = StandardCharsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(payload, 2, payload.length - 2)).toString();
                    return new Object[] {code, reason};
                } catch (CharacterCodingException e) {
                    throw new Violation(1007, "close reason is not UTF-8");
                }
            }
            default -> throw new Violation(1002, "unknown opcode");
        }
        return null;
    }

    private static boolean validCode(int code) {
        return code >= 1000 && code <= 1003 || code >= 1007 && code <= 1014 || code >= 3000 && code <= 4999;
    }

    /** Fails at the first bad byte of a fragmented text, not only at its end. */
    private void checkText(byte[] bytes, int end, boolean last) throws Violation {
        ByteBuffer from = ByteBuffer.wrap(bytes, validated, end - validated);
        CoderResult result;
        do {
            scratch.clear();
            result = utf8.decode(from, scratch, last);
            if (result.isError()) throw new Violation(1007, "text is not UTF-8");
        } while (result.isOverflow());
        validated = from.position();
    }

    /** All connections together may only hold so much of what clients send, as with the bodies of requests. */
    private void take(long bytes) throws Violation {
        if (!share.take(bytes)) throw new Violation(1013, "too much data in memory");
    }

    private void deliver() throws Violation {
        long before = share.held();
        byte[] bytes;
        if (compressed) {
            bytes = inflate();
        } else {
            if (message.length <= KEPT_BUFFER) take(length);     // else the buffer goes, and its share is that of the copy
            bytes = Arrays.copyOf(message, length);
        }
        int type = kind;
        kind = 0;
        length = 0;
        emptyFragments = 0;
        messageSince = 0;
        if (message.length > KEPT_BUFFER) {
            before -= message.length;
            message = new byte[0];
        }
        try {
            handle(type, bytes);
        } finally {
            share.free(share.held() - before);
        }
    }

    private void handle(int type, byte[] bytes) throws Violation {
        if (!isOpen()) return;                                   // we have said goodbye: only the client's close counts now
        if (type == TEXT) {
            if (compressed) {                                    // validated is still 0
                checkText(bytes, bytes.length, true);
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            call(() -> handler.message(this, text));
        } else {
            call(() -> handler.message(this, bytes));
        }
    }

    private byte[] inflate() throws Violation {
        byte[] in = Arrays.copyOf(message, length + TAIL.length);
        System.arraycopy(TAIL, 0, in, length, TAIL.length);
        int size = Math.min(maxMessageBytes, Math.max(512, length * 3));
        take(size);
        byte[] out = new byte[size];
        int n = 0;
        inflater.reset();
        inflater.setInput(in);
        try {
            while (true) {
                if (n == out.length) {
                    if (n == maxMessageBytes) {
                        byte[] more = new byte[1];
                        if (inflater.inflate(more) > 0) throw new Violation(1009, "message too large");
                        break;
                    }
                    size = (int) Math.min(maxMessageBytes, out.length * 2L);
                    take(size - out.length);
                    out = Arrays.copyOf(out, size);
                }
                int got = inflater.inflate(out, n, out.length - n);
                n += got;
                if (inflater.finished()) {                       // a final block mid-message: what follows starts afresh
                    int rest = inflater.getRemaining();
                    if (rest == 0) break;
                    inflater.reset();
                    inflater.setInput(in, in.length - rest, rest);
                } else if (got == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    break;
                }
            }
        } catch (DataFormatException e) {
            throw new Violation(1007, "bad compressed data");
        }
        return Arrays.copyOf(out, n);
    }

    // ---- writing

    @Override public void send(String text) throws IOException {
        sendData(TEXT, text.getBytes(StandardCharsets.UTF_8));
    }

    @Override public void send(byte[] binary) throws IOException {
        sendData(BINARY, binary);
    }

    private void sendData(int opcode, byte[] payload) throws IOException {
        boolean queued;
        lock.lock();
        try {
            if (closeQueued || dead || finished) throw new IOException("the socket is closed");
            boolean squeeze = deflater != null && payload.length >= 64;
            queued = enqueue(frameOf(opcode, squeeze ? deflate(payload) : payload, squeeze), false);
        } finally {
            lock.unlock();
        }
        if (!queued) throw new IOException("the client is not reading: disconnected");
    }

    /** Caller holds the lock. */
    private byte[] deflate(byte[] payload) {
        deflater.reset();
        deflater.setInput(payload);
        byte[] out = new byte[payload.length / 2 + 64];
        int n = 0;
        while (true) {
            n += deflater.deflate(out, n, out.length - n, Deflater.SYNC_FLUSH);
            if (n < out.length) break;
            out = Arrays.copyOf(out, out.length * 2);
        }
        return Arrays.copyOf(out, n - TAIL.length);
    }

    @Override public void close(int code, String reason) {
        if (!validCode(code)) throw new IllegalArgumentException("not a close code that may be sent: " + code);
        byte[] text = reason.getBytes(StandardCharsets.UTF_8);
        int keep = Math.min(text.length, 123);
        while (keep < text.length && keep > 0 && (text[keep] & 0xc0) == 0x80) keep--;     // never half a character
        byte[] payload = new byte[2 + keep];
        payload[0] = (byte) (code >>> 8);
        payload[1] = (byte) code;
        System.arraycopy(text, 0, payload, 2, keep);
        lock.lock();
        try {
            if (closeQueued) return;
            enqueue(frameOf(CLOSE, payload, false), true);
            closingSince = System.nanoTime();
        } finally {
            lock.unlock();
        }
    }

    private static byte[] frameOf(int opcode, byte[] payload, boolean compressed) {
        int n = payload.length;
        int head = n < 126 ? 2 : n < 65536 ? 4 : 10;
        byte[] frame = new byte[head + n];
        frame[0] = (byte) (0x80 | (compressed ? 0x40 : 0) | opcode);
        if (head == 2) {
            frame[1] = (byte) n;
        } else if (head == 4) {
            frame[1] = 126;
            frame[2] = (byte) (n >>> 8);
            frame[3] = (byte) n;
        } else {
            frame[1] = 127;
            ByteBuffer.wrap(frame, 2, 8).putLong(n);
        }
        System.arraycopy(payload, 0, frame, head, n);
        return frame;
    }

    private boolean enqueue(byte[] frame, boolean last) {
        lock.lock();
        try {
            if (closeQueued || dead) return true;
            // one large message may always go; a backlog on top of it may not
            if (!last && queuedBytes > 0 && queuedBytes + frame.length > cfg.maxUnsentBytes) {
                abort();
                return false;
            }
            closeQueued = last;
            queue.add(frame);
            queuedBytes += frame.length;
            queuedSomething.signalAll();
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void write(OutputStream out) {
        try {
            while (true) {
                byte[] next;
                lock.lock();
                try {
                    while (queue.isEmpty()) {
                        if (finished || dead) return;
                        queuedSomething.await();
                    }
                    next = queue.poll();
                } finally {
                    lock.unlock();
                }
                writeStart = System.nanoTime();
                wakeups.write(out, next, 0, next.length);
                writeStart = 0;
                if ((next[0] & 0x0f) == CLOSE) {
                    closingSince = System.nanoTime();
                    goodbyeSent = true;
                }
                lock.lock();
                try {
                    queuedBytes -= next.length;
                } finally {
                    lock.unlock();
                }
            }
        } catch (IOException e) {
            abort();
        } catch (InterruptedException e) {
            abort();
            Thread.currentThread().interrupt();
        } finally {
            writeStart = 0;
        }
    }

    /** Reads on for a moment so that closing with unread data does not wipe out our close frame. */
    private void discard(InputStream in) {
        closingSince = System.nanoTime();
        try {
            byte[] rest = new byte[8192];
            for (int left = 64 * 1024; left > 0; ) {
                int n = in.read(rest);
                if (n < 0) return;
                left -= n;
            }
        } catch (IOException ignored) {
            // the sweeper or the client closed first
        }
    }

    // ---- sweeper

    @Override public void sweep(long now) {
        // two seconds for the client's answer, but what was sent before close() has to leave first
        long patience = goodbyeSent ? TimeUnit.SECONDS.toNanos(2) : cfg.writeTimeoutNanos;
        long closing = closingSince;
        if (closing != 0 && now - closing > patience) {
            abort();
            return;
        }
        long write = writeStart;
        if (write != 0 && now - write > cfg.writeTimeoutNanos) {
            expire("write");
            return;
        }
        if (closing != 0) return;
        if (server.isDraining()) {
            Thread.startVirtualThread(() -> close(1001, "server is stopping"));
            return;
        }
        if (inHandler) return;
        long since = messageSince;
        if (since != 0 && now - since > cfg.bodyTimeoutNanos) {
            expire("body");
        } else if (now - lastHeard > cfg.idleTimeoutNanos) {
            expire("idle");
        } else if (!pinged && now - lastHeard > cfg.idleTimeoutNanos / 2) {
            pinged = true;                                       // a live client answers, and the clock starts again
            Thread.startVirtualThread(() -> enqueue(frameOf(PING, new byte[0], false), false));
        }
    }

    private void expire(String phase) {
        server.timeouts.increment();
        server.notifyTimedOut(request.remoteAddress(), phase);
        abort();
    }

    @Override public void abort() {
        dead = true;
        abort.run();
        lock.lock();
        try {
            queuedSomething.signalAll();
        } finally {
            lock.unlock();
        }
    }

    // ---- bytes

    private static int one(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException("closed inside a frame");
        return b;
    }

    private static byte[] exactly(InputStream in, int n) throws IOException {
        byte[] b = in.readNBytes(n);
        if (b.length < n) throw new EOFException("closed inside a frame");
        return b;
    }

    private static void unmask(byte[] b, int off, int len, byte[] mask) {
        for (int i = 0; i < len; i++) b[off + i] ^= mask[i & 3];
    }
}
