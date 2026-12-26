package io.github.b077as.summer.http;

import java.net.SocketAddress;
import java.util.Arrays;
import java.util.function.Supplier;

/**
 * Turns a stream of bytes into requests: framing, limits and the strict parser, with no knowledge of sockets. Both transports use it
 * (non-blocking plaintext connections and blocking TLS connections), and tests can drive it with plain byte arrays. Fragmentation is invisible:
 * the same bytes in any slicing give the same requests.
 *
 * Not thread safe except for the {@code volatile} progress fields a timeout sweeper may read.
 */
final class RequestAssembler implements ChunkedDecoder.Sink {
    /** Receiver of what the assembler finds. Called synchronously from {@link #onData}. */
    interface Sink {
        void request(Request request, boolean closeAfter);
        void rejected(ParseException error);
        /** The client sent {@code Expect: 100-continue} and a body is coming. */
        void sendContinue();
        /** The input is too large to buffer: give up on the connection. */
        void overflow();
        /** The largest body the handler takes from this request as a stream, 0 if none. */
        default long streamLimit(Request head) { return 0; }
        /** This connection as the source of a body that its handler reads while it arrives. */
        default BodyStream.Transport transport() { throw new IllegalStateException(); }
        /** The rest of such a body is not worth reading; its handler knows, and will answer. */
        default void bodyFailed() { }
    }

    /** What the assembler is currently waiting for (drives timeouts). */
    enum Waiting { IDLE, HEAD, BODY, CLOSED }

    private static final byte[] NO_BODY = new byte[0];
    /** What may lie between the connection and a handler that reads the body as it arrives. */
    static final int STREAM_BUFFER = 256 * 1024;

    private enum State { HEAD, BODY_FIXED, BODY_CHUNKED, CLOSING }

    private final ServerConfig cfg;
    private final Sink sink;
    private final Supplier<SocketAddress> remote;
    private final TlsInfo tls;

    private byte[] in;                 // spill buffer, only while a request is incomplete
    private int inLen;
    private volatile State state = State.HEAD;
    private ParsedHead head;
    private BodyBuffer body;
    private volatile BodyStream stream;  // instead of body, once the handler has the request; also read by whoever closes the connection
    private ChunkedDecoder chunked;
    private long bodyRemaining;
    private volatile long phaseStart;  // nanoTime when the current head/body started arriving; 0 = idle

    private final RequestMemory.Share share;

    RequestAssembler(ServerConfig cfg, Sink sink, Supplier<SocketAddress> remote, TlsInfo tls) {
        this(cfg, sink, remote, tls, new RequestMemory.Share(null));
    }

    RequestAssembler(ServerConfig cfg, Sink sink, Supplier<SocketAddress> remote, TlsInfo tls, RequestMemory.Share share) {
        this.cfg = cfg; this.sink = sink; this.remote = remote; this.tls = tls; this.share = share;
    }

    /** Reading was stopped on purpose for a while: that time does not count against the client. */
    void restartClock() { if (phaseStart != 0) phaseStart = System.nanoTime(); }

    /** True when nothing is buffered and no request is half-received. */
    boolean isIdle() { return state == State.HEAD && inLen == 0 && phaseStart == 0; }

    boolean isClosing() { return state == State.CLOSING; }

    Waiting waiting() {
        State s = state;
        if (s == State.CLOSING) return Waiting.CLOSED;
        if (s == State.BODY_FIXED || s == State.BODY_CHUNKED) return Waiting.BODY;
        return phaseStart == 0 && inLen == 0 ? Waiting.IDLE : Waiting.HEAD;
    }

    long phaseStartNanos() { return phaseStart; }

    /** Stop accepting input (after an error or a final request). */
    void stop() {
        abandon(400, "the connection is closing");
        if (body != null) body.discard();
        dropInput();
        state = State.CLOSING; head = null; body = null; stream = null; chunked = null; phaseStart = 0;
    }

    /** Any thread: the body that is being streamed, if there is one, will not be complete. */
    void abandon(int status, String reason) {
        BodyStream s = stream;
        if (s != null) s.fail(status, reason);
    }

    /** The body whose handler already has the request, or null. */
    BodyStream stream() { return stream; }

    private void dropInput() {
        if (in != null) share.free(in.length);
        in = null;
        inLen = 0;
    }

    /** New bytes arrived. Only valid for the duration of the call. */
    void onData(byte[] data, int off, int end) {
        if (state == State.CLOSING) return;
        try {
            if (inLen == 0) {
                int consumed = process(data, off, end, true);
                if (consumed < end && state != State.CLOSING) stash(data, off + consumed, end);
            } else {
                boolean lf = false;
                for (int i = off; i < end; i++) if (data[i] == '\n') { lf = true; break; }
                if (!stash(data, off, end)) return;
                int consumed = process(in, 0, inLen, lf);
                compact(consumed);
            }
        } catch (ParseException e) {
            boolean handled = stream != null;
            abandon(e.status, e.getMessage());
            stop();
            if (handled) sink.bodyFailed();
            else sink.rejected(e);
        }
    }

    /** Body bytes. The first that do not fit in memory are the moment to ask whether the handler takes more. */
    @Override public void append(byte[] b, int off, int n) throws ParseException {
        if (state == State.CLOSING) return;
        if (stream == null) {
            if ((long) body.length() + n <= cfg.maxBodyBytes || !stream(0)) {
                body.append(b, off, n);
                return;
            }
            if (state == State.CLOSING) return;
        }
        if (!stream.push(b, off, n)) throw new ParseException(503, "too much request data in memory");
    }

    /** Hands the request over with its body still on the way. False if the handler does not take one of this size. */
    private boolean stream(long length) throws ParseException {
        ParsedHead h = head;
        long limit = sink.streamLimit(new Request(h.method, h.target, h.rawPath, h.rawQuery, h.http10, h.headers, NO_BODY, remote.get(), tls));
        if (limit <= cfg.maxBodyBytes || length > limit) return false;
        byte[] first = body.toArray();
        body = null;
        share.free(first.length);
        RequestMemory.Share own = share.another();
        if (!own.take(first.length)) throw new ParseException(503, "too much request data in memory");
        BodyStream s = new BodyStream(sink.transport(), first, limit, STREAM_BUFFER, cfg.bodyTimeoutNanos,
                length > 0 && h.expectContinue && !h.http10, own);
        stream = s;
        phaseStart = 0;
        sink.request(new Request(h.method, h.target, h.rawPath, h.rawQuery, h.http10, h.headers, null, s, remote.get(), tls), closeAfter(h));
        return true;
    }

    private static boolean closeAfter(ParsedHead h) { return !h.keepAlive || WsUpgrade.isRequest(h.headers); }

    private void bodyDone() {
        BodyStream s = stream;
        if (s == null) {
            complete(body.toArray());
            return;
        }
        state = closeAfter(head) ? State.CLOSING : State.HEAD;
        head = null; chunked = null; phaseStart = 0;
        stream = null;
        s.end();
    }

    /** @return bytes consumed from {@code b[off..end)} */
    private int process(byte[] b, int off, int end, boolean mayCompleteHead) throws ParseException {
        int pos = off;
        while (pos < end && state != State.CLOSING) {
            switch (state) {
                case HEAD -> {
                    if (phaseStart == 0) phaseStart = System.nanoTime();
                    if (!mayCompleteHead) {                    // no line feed in what is new; but a line may not go on for ever
                        if (end - pos > cfg.maxHeaderBytes + 4) throw new ParseException(431, "request header fields too large");
                        return pos - off;
                    }
                    ParsedHead h = new ParsedHead();
                    h.mayBeLarge = true;
                    int n = Http1Parser.parseHead(b, pos, end, cfg, h);
                    if (n == 0) {
                        if (end - pos > cfg.maxHeaderBytes + 4) throw new ParseException(431, "request header fields too large");
                        return pos - off;
                    }
                    pos += n;
                    head = h;
                    if (h.contentLength > cfg.maxBodyBytes) {
                        state = State.BODY_FIXED; bodyRemaining = h.contentLength; body = new BodyBuffer(cfg.maxBodyBytes, share);
                        if (!stream(h.contentLength)) throw new ParseException(413, "body too large");
                        continue;
                    }
                    boolean hasBody = h.chunked || h.contentLength > 0;
                    if (hasBody && h.expectContinue && !h.http10) sink.sendContinue();   // HTTP/1.0 knows no 1xx
                    if (h.chunked) {
                        state = State.BODY_CHUNKED; chunked = new ChunkedDecoder(); body = new BodyBuffer(cfg.maxBodyBytes, share);
                        phaseStart = System.nanoTime();
                    } else if (h.contentLength > 0) {
                        state = State.BODY_FIXED; bodyRemaining = h.contentLength; body = new BodyBuffer(cfg.maxBodyBytes, share);
                        phaseStart = System.nanoTime();
                    } else {
                        complete(NO_BODY);
                    }
                }
                case BODY_FIXED -> {
                    int take = (int) Math.min(bodyRemaining, end - pos);
                    append(b, pos, take);
                    pos += take;
                    bodyRemaining -= take;
                    if (bodyRemaining == 0) bodyDone();
                }
                case BODY_CHUNKED -> {
                    ChunkedDecoder decoder = chunked;
                    pos = decoder.decode(b, pos, end, this);
                    if (state != State.CLOSING && decoder.done()) bodyDone();
                }
                case CLOSING -> { }
            }
        }
        return pos - off;
    }

    private void complete(byte[] bodyBytes) {
        ParsedHead h = head;
        Request r = new Request(h.method, h.target, h.rawPath, h.rawQuery, h.http10, h.headers, bodyBytes, remote.get(), tls);
        head = null; body = null; chunked = null; phaseStart = 0;
        boolean closeAfter = closeAfter(h);
        state = closeAfter ? State.CLOSING : State.HEAD;
        sink.request(r, closeAfter);
    }

    private boolean stash(byte[] src, int off, int end) throws ParseException {
        int n = end - off;
        if (n == 0) return true;
        if ((long) inLen + n > (long) cfg.maxHeaderBytes + cfg.maxBodyBytes + 8192) { stop(); sink.overflow(); return false; }
        int before = in == null ? 0 : in.length;
        if (inLen + n > before) {
            int size = in == null ? Math.max(512, n * 2) : Math.max(before * 2, inLen + n);
            if (!share.take(size - before)) throw new ParseException(503, "too much request data in memory");
            in = in == null ? new byte[size] : Arrays.copyOf(in, size);
        }
        System.arraycopy(src, off, in, inLen, n);
        inLen += n;
        return true;
    }

    private void compact(int consumed) {
        if (consumed >= inLen) { dropInput(); return; }
        if (consumed > 0) { System.arraycopy(in, consumed, in, 0, inLen - consumed); inLen -= consumed; }
    }
}
