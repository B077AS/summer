package io.github.b077as.summer.http;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One HTTP/2 connection (RFC 9113), over TLS or as h2c. It is blocking code: the connection's virtual thread reads frames,
 * each request runs on a virtual thread of its own, and they take turns writing. {@code state} guards streams and windows,
 * {@code writing} guards the socket (frames are queued, and its holder sends them all); neither is taken while the other is held for longer than a field update.
 * <p>
 * Everything a client can make us do is bounded: streams in work (a reset stream counts until its handler returns), resets
 * and control frames per time window, buffered request bytes, header blocks, and the time a write may make no progress.
 */
final class H2Connection implements Protocol.Session, Swept {
    private static final System.Logger LOG = System.getLogger("io.github.b077as.summer.http");

    static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final int INITIAL_WINDOW = 65_535;
    private static final long MAX_WINDOW = Integer.MAX_VALUE;
    private static final int CHUNK = H2FrameReader.MAX_FRAME_SIZE;
    private static final int HIGH_WATER = 4 * CHUNK;
    private static final long BUDGET_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int BUDGET = 100;
    private static final int REMEMBERED_STREAMS = 256;
    /** For a body that is read as it arrives: with the usual window one round trip brings no more than 64 KB of it. */
    private static final int LARGE_WINDOW = 1024 * 1024;
    /** So many bodies of one connection get the large window. */
    private static final int LARGE_WINDOWS = 4;

    private final class Stream implements BodyStream.Transport {
        final int id;
        final long openedAt = System.nanoTime();
        Headers headers;
        Method method;
        String target;
        BodyBuffer body;
        long contentLength = -1;
        int unacknowledged;
        long buffered;
        long sendWindow;                  // guarded by state
        volatile boolean remoteClosed;
        boolean dispatched;
        volatile BodyStream incoming;     // instead of body, once the handler has the request
        boolean largeWindow;              // guarded by state
        long received;
        int window;                       // of ours for this stream; what follows is about incoming only
        private int taken;                // guarded by this: not given back yet
        boolean released;                 // guarded by state
        volatile boolean reset;
        boolean sending;                  // guarded by state: over for the client, but its handler is still handing over bytes
        long waited;                      // guarded by state: for window, since the last CHUNK got through
        int progress;                     // guarded by state
        final Condition windowOpened;     // of this stream alone
        final RequestMemory.Share share;

        Stream(int id, Condition windowOpened, RequestMemory.Share share) {
            this.id = id;
            this.windowOpened = windowOpened;
            this.share = share;
        }

        @Override public void askForBody() throws IOException { H2Connection.this.sendContinue(this); }

        /** Any thread. The window opens again by what the handler has taken, and by no more: that is what stops a client that is too fast. */
        @Override public void taken(int n) {
            int back;
            synchronized (this) {
                taken += n;
                if (taken < window / 2) return;
                back = taken;
                taken = 0;
            }
            if (remoteClosed || reset || closed) return;
            try {
                send(H2FrameWriter.windowUpdate(id, back));
            } catch (IOException gone) {
                // the connection is, and the handler hears of it when it reads on
            }
        }

        @Override public boolean pull() { return false; }

        @Override public void timedOut() {
            server.timeouts.increment();
            server.notifyTimedOut(remote, "body");
        }
    }

    /** Counts events that cost us work and bring nothing, over a fixed window. */
    private static final class Budget {
        private long since = System.nanoTime();
        private int count;

        synchronized boolean spend() {
            long now = System.nanoTime();
            if (now - since > BUDGET_WINDOW_NANOS) {
                since = now;
                count = 0;
            }
            return ++count <= BUDGET;
        }
    }

    private final HttpServer server;
    private final ServerConfig cfg;
    private final InputStream in;
    private final OutputStream out;
    private final Runnable abort;
    private final SocketAddress remote;
    private final TlsInfo tls;

    private final H2FrameReader reader;
    private final HpackDecoder decoder;
    private final LostWakeups wakeups = new LostWakeups();
    private final Budget resets = new Budget();
    private final Budget noise = new Budget();

    private final ReentrantLock state = new ReentrantLock();
    /** The connection's window opened. One sender is woken, and wakes the next if it leaves some: a client that opens it byte by byte must not wake them all. */
    private final Condition windowOpened = state.newCondition();
    private final Condition sent = state.newCondition();
    private volatile int sending;                    // streams with Stream.sending; guarded by state for writes
    private final ReentrantLock writing = new ReentrantLock();
    private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
    /** Ids that are over, true if we reset them: frames for those are ignored, as the client may not know yet. */
    private final Map<Integer, Boolean> over = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;
        @Override protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> eldest) { return size() > REMEMBERED_STREAMS; }
    };
    private final long maxBuffered;

    private volatile int working;                    // streams open or with a handler still running; guarded by state for writes
    private long buffered;                           // request body bytes held; guarded by state
    private long connectionWindow = INITIAL_WINDOW;  // ours to send; guarded by state
    private long peerStreamWindow = INITIAL_WINDOW;  // guarded by state
    private int connectionUnacknowledged;            // reader thread
    private boolean largeConnectionWindow;           // reader thread
    private int largeWindows;                        // guarded by state
    private int lastStreamId;                        // reader thread writes
    private boolean tableSizeUpdateDue;              // guarded by outbox
    private final ConcurrentLinkedQueue<ByteBuffer> outbox = new ConcurrentLinkedQueue<>();     // whole frames, to be sent
    private final AtomicInteger queued = new AtomicInteger();                                   // their bytes
    private final byte[] pending = new byte[2 * CHUNK];      // guarded by writing: where they are gathered for one write
    private volatile boolean closed;
    private volatile boolean goingAway;
    private volatile boolean prefaceSeen;
    private volatile long writeStart;
    private volatile long closingSince;
    private volatile long lastActive = System.nanoTime();
    private final long startedAt = System.nanoTime();

    H2Connection(HttpServer server, ServerConfig cfg, InputStream in, OutputStream out, Runnable abort, SocketAddress remote,
                 TlsInfo tls) {
        this.server = server;
        this.cfg = cfg;
        this.in = new BufferedInputStream(in, CHUNK);
        this.out = out;
        this.abort = abort;
        this.remote = remote;
        this.tls = tls;
        this.reader = new H2FrameReader(this.in, cfg.maxHeaderBytes);
        this.decoder = new HpackDecoder(Hpack.DEFAULT_TABLE_SIZE, cfg.maxHeaderBytes, cfg.maxHeaderCount + 8);
        this.maxBuffered = Math.max(4L << 20, 4L * cfg.maxBodyBytes);
    }

    /** Serves the connection until it ends. The caller closes the socket. */
    @Override public void run() throws IOException {
        wakeups.readingThread();
        try {
            serve();
        } catch (H2Error e) {
            fail(e.code(), e.getMessage());
        } catch (HpackException e) {
            fail(e.tooLarge() ? H2Error.ENHANCE_YOUR_CALM : H2Error.COMPRESSION_ERROR, e.getMessage());
        } finally {
            closed = true;
            signal();
            for (Stream s : streams.values()) if (!s.dispatched) release(s);
            // a handler stuck writing to a client that does not read would otherwise hold up closing the socket
            if (writing.tryLock()) {
                try {
                    drain();
                } catch (IOException gone) {
                    // the caller closes the socket next
                } finally {
                    writing.unlock();
                }
            } else {
                abort.run();
            }
        }
    }

    private void serve() throws IOException, H2Error, HpackException {
        send(H2FrameWriter.settings(3, cfg.maxConcurrentStreams, 6, cfg.maxHeaderBytes));
        if (!Arrays.equals(in.readNBytes(PREFACE.length), PREFACE)) {
            throw H2Error.connection(H2Error.PROTOCOL_ERROR, "bad preface");
        }
        boolean first = true;
        while (!closed) {
            H2Frame frame;
            try {
                frame = reader.next();
                if (frame == null) return;
                if (first && !(frame instanceof H2Frame.Settings s && !s.ack())) {
                    throw H2Error.connection(H2Error.PROTOCOL_ERROR, "the first frame must be SETTINGS");
                }
                first = false;
                prefaceSeen = true;
                handle(frame);
            } catch (H2Error e) {
                if (e.streamId() == 0) throw e;
                refuse(e.streamId(), e.code());
            }
        }
    }

    private void handle(H2Frame frame) throws IOException, H2Error, HpackException {
        switch (frame) {
            case H2Frame.HeaderBlock h -> headers(h);
            case H2Frame.Data d -> data(d);
            case H2Frame.WindowUpdate w -> windowUpdate(w);
            case H2Frame.Settings s -> settings(s);
            case H2Frame.Reset r -> reset(r);
            case H2Frame.Ping p -> {
                spendNoise();
                if (!p.ack()) send(H2FrameWriter.pingAck(p.payload()));
            }
            case H2Frame.GoAway g -> goingAway = true;
            case H2Frame.Ignored i -> spendNoise();
        }
    }

    // ---- frames

    private void headers(H2Frame.HeaderBlock h) throws IOException, H2Error, HpackException {
        // decoded before anything else is decided: the table has to follow the client's, whatever becomes of the stream
        Headers fields = new Headers();
        boolean[] upperCase = {false};
        decoder.decode(h.block(), 0, h.block().length, (name, value) -> {
            for (int i = 0; i < name.length(); i++) {
                if (name.charAt(i) >= 'A' && name.charAt(i) <= 'Z') upperCase[0] = true;
            }
            fields.add(name, value);
        });
        int id = h.streamId();
        Stream open = streams.get(id);
        if (open != null) {
            trailers(open, fields, h.endStream());
            return;
        }
        if ((id & 1) == 0) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "a client uses odd stream ids");
        if (id <= lastStreamId) {
            Boolean ours = remembered(id);
            if (Boolean.TRUE.equals(ours)) return;
            throw H2Error.connection(ours == null ? H2Error.PROTOCOL_ERROR : H2Error.STREAM_CLOSED, "HEADERS on an old stream");
        }
        lastStreamId = id;
        lastActive = System.nanoTime();
        awaitSenders();
        if (goingAway || working >= cfg.maxConcurrentStreams) {
            refuse(id, H2Error.REFUSED_STREAM);
            return;
        }
        if (upperCase[0]) throw new H2Error(H2Error.PROTOCOL_ERROR, id, "upper case in a header name");
        Stream s = new Stream(id, state.newCondition(), new RequestMemory.Share(server.memory));
        state.lock();
        try {
            s.sendWindow = peerStreamWindow;
            streams.put(id, s);
            working++;
        } finally {
            state.unlock();
        }
        server.requests.increment();
        int status = describe(s, fields);
        if (status != 0) {
            s.remoteClosed = h.endStream();
            answer(s, status);
            return;
        }
        if (h.endStream()) {
            complete(s);
            return;
        }
        s.body = new BodyBuffer(cfg.maxBodyBytes, s.share);
        boolean expects = "100-continue".equalsIgnoreCase(s.headers.first("expect"));
        if (s.contentLength > cfg.maxBodyBytes) {
            if (!stream(s, expects)) answer(s, 413);
        } else if (expects) {
            sendContinue(s);
        }
    }

    private void sendContinue(Stream s) throws IOException {
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        HpackEncoder.field(block, ":status", "100");
        sendHeaders(s.id, block.toByteArray(), false);
    }

    /** Calls the handler with the body still on the way. False if it does not take one of this size, or of more than fits in memory. */
    private boolean stream(Stream s, boolean expects) throws IOException {
        long limit = server.streamLimit(request(s, new byte[0], null));
        if (limit <= cfg.maxBodyBytes || s.contentLength > limit) return false;
        boolean large;
        state.lock();
        try {
            large = largeWindows < LARGE_WINDOWS;
            if (large) largeWindows++;
            s.largeWindow = large;
            buffered -= s.buffered;                          // from here on the window is the limit, and maxBufferedBytes
            s.buffered = 0;
        } finally {
            state.unlock();
        }
        s.window = large ? LARGE_WINDOW : INITIAL_WINDOW;
        s.incoming = new BodyStream(s, s.body.toArray(), limit, s.window, cfg.bodyTimeoutNanos, expects, s.share);
        s.body = null;
        int more = s.unacknowledged + s.window - INITIAL_WINDOW;
        s.unacknowledged = 0;
        if (more > 0) send(H2FrameWriter.windowUpdate(s.id, more));
        if (large && !largeConnectionWindow) {
            largeConnectionWindow = true;
            send(H2FrameWriter.windowUpdate(0, LARGE_WINDOW - INITIAL_WINDOW));
        }
        dispatch(s, request(s, null, s.incoming));
        return true;
    }

    /**
     * Turns the decoded list into a request, under the same rules as HTTP/1.1 (RFC 9113 section 8).
     *
     * @return 0, or the status to answer a well formed request with that we will not serve
     */
    private int describe(Stream s, Headers fields) throws H2Error {
        String method = null;
        String path = null;
        String scheme = null;
        String authority = null;
        Headers headers = new Headers();
        String host = null;
        StringBuilder cookie = null;
        boolean regular = false;
        for (int i = 0; i < fields.size(); i++) {
            String name = fields.nameAt(i);
            String value = fields.valueAt(i);
            checkValue(s.id, value);
            if (name.startsWith(":")) {
                if (regular) throw malformed(s.id, "pseudo-header after a header");
                switch (name) {
                    case ":method" -> method = once(s.id, method, value);
                    case ":path" -> path = once(s.id, path, value);
                    case ":scheme" -> scheme = once(s.id, scheme, value);
                    case ":authority" -> authority = once(s.id, authority, value);
                    default -> throw malformed(s.id, "unknown pseudo-header");
                }
                continue;
            }
            regular = true;
            checkName(s.id, name);
            switch (name) {
                case "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade" ->
                        throw malformed(s.id, "connection-specific header");
                case "te" -> {
                    if (!value.equalsIgnoreCase("trailers")) throw malformed(s.id, "te other than trailers");
                }
                case "host" -> {
                    host = once(s.id, host, value);
                    continue;
                }
                case "content-length" -> {
                    if (s.contentLength >= 0 || !value.matches("0|[1-9][0-9]{0,17}")) throw malformed(s.id, "bad content-length");
                    s.contentLength = Long.parseLong(value);
                }
                case "cookie" -> {
                    if (cookie == null) cookie = new StringBuilder(value);
                    else cookie.append("; ").append(value);
                    continue;
                }
                default -> { }
            }
            headers.add(name, value);
        }
        if (method == null || scheme == null || path == null || path.isEmpty()) {
            if (!"CONNECT".equals(method)) throw malformed(s.id, "a pseudo-header is missing");
            s.headers = headers;
            return 501;
        }
        if (!scheme.equals("https") && !scheme.equals("http")) throw malformed(s.id, "unknown scheme");
        if (authority != null && host != null && !authority.equalsIgnoreCase(host)) throw malformed(s.id, "host differs from :authority");
        String name = authority != null ? authority : host;
        if (name == null || name.isEmpty() || !Http1Parser.validHost(name)) throw malformed(s.id, "missing or invalid authority");
        headers.add("host", name);
        if (cookie != null) headers.add("cookie", cookie.toString());
        s.headers = headers;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '#') throw malformed(s.id, "invalid character in :path");
        }
        if (Http1Parser.backslashInPath(path)) throw malformed(s.id, "backslash in the path");
        byte[] verb = method.getBytes(StandardCharsets.ISO_8859_1);
        s.method = Method.parse(verb, 0, verb.length);
        s.target = path;
        if (s.method == null) return 501;
        if (!(path.startsWith("/") || path.equals("*") && s.method == Method.OPTIONS)) throw malformed(s.id, "invalid :path");
        if (path.length() > cfg.maxRequestLine) return 414;
        if (headers.size() > cfg.maxHeaderCount) return 431;
        String expect = headers.first("expect");
        if (expect != null && !expect.equalsIgnoreCase("100-continue")) return 417;
        return 0;
    }

    private static H2Error malformed(int id, String why) { return new H2Error(H2Error.PROTOCOL_ERROR, id, why); }

    private static String once(int id, String previous, String value) throws H2Error {
        if (previous != null) throw malformed(id, "a field that may appear once appears twice");
        return value;
    }

    private static void checkName(int id, String name) throws H2Error {
        if (name.isEmpty()) throw malformed(id, "empty header name");
        for (int i = 0; i < name.length(); i++) {
            if (!HeaderChars.isTokenChar(name.charAt(i))) throw malformed(id, "invalid character in a header name");
        }
    }

    private static void checkValue(int id, String value) throws H2Error {
        for (int i = 0; i < value.length(); i++) {
            if (!HeaderChars.isValueByte((byte) value.charAt(i))) throw malformed(id, "control character in a header value");
        }
        int n = value.length();
        if (n > 0 && (value.charAt(0) <= ' ' || value.charAt(n - 1) <= ' ')) throw malformed(id, "space around a header value");
    }

    /** Request trailers are checked and dropped: nothing here reads them. */
    private void trailers(Stream s, Headers fields, boolean endStream) throws IOException, H2Error {
        if (s.remoteClosed) throw new H2Error(H2Error.STREAM_CLOSED, s.id, "HEADERS after the end of the request");
        if (!endStream) throw malformed(s.id, "trailers that do not end the stream");
        for (int i = 0; i < fields.size(); i++) {
            checkName(s.id, fields.nameAt(i));
            checkValue(s.id, fields.valueAt(i));
        }
        complete(s);
    }

    private void data(H2Frame.Data d) throws IOException, H2Error {
        int id = d.streamId();
        if ((id & 1) == 0 || id > lastStreamId) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "DATA on an idle stream");
        // the connection window is given back as soon as the bytes are read; what is kept is bounded below
        connectionUnacknowledged += d.flowLength();
        if (connectionUnacknowledged >= INITIAL_WINDOW / 2) {
            send(H2FrameWriter.windowUpdate(0, connectionUnacknowledged));
            connectionUnacknowledged = 0;
        }
        Stream s = streams.get(id);
        if (s == null || s.remoteClosed) {
            if (s == null && Boolean.TRUE.equals(remembered(id))) return;
            throw new H2Error(H2Error.STREAM_CLOSED, id, "DATA after the end of the request");
        }
        byte[] bytes = d.data();
        if (bytes.length == 0 && !d.endStream()) spendNoise();
        s.received += bytes.length;
        if (s.incoming == null && s.received > cfg.maxBodyBytes) stream(s, false);
        if (s.incoming != null) {
            arrived(s, d);
            return;
        }
        try {
            s.body.append(bytes, 0, bytes.length);
        } catch (ParseException tooLarge) {
            if (!s.reset) answer(s, tooLarge.status);
            return;
        }
        s.buffered += bytes.length;
        state.lock();
        boolean full;
        try {
            buffered += bytes.length;
            full = buffered > maxBuffered;
        } finally {
            state.unlock();
        }
        if (full) {
            refuse(id, H2Error.ENHANCE_YOUR_CALM);
        } else if (d.endStream()) {
            complete(s);
        } else {
            s.unacknowledged += d.flowLength();
            if (s.unacknowledged >= INITIAL_WINDOW / 2) {
                send(H2FrameWriter.windowUpdate(id, s.unacknowledged));
                s.unacknowledged = 0;
            }
        }
    }

    /** More of a body whose handler is already at work. */
    private void arrived(Stream s, H2Frame.Data d) throws IOException, H2Error {
        byte[] bytes = d.data();
        if (s.contentLength >= 0 && s.received > s.contentLength) throw malformed(s.id, "body differs from content-length");
        try {
            if (!s.incoming.push(bytes, 0, bytes.length)) {
                throw new H2Error(H2Error.FLOW_CONTROL_ERROR, s.id, "more than the window allows");
            }
        } catch (ParseException e) {
            server.parseErrors.increment();
            s.incoming.fail(e.status, e.getMessage());          // the handler answers, and what still comes is dropped
        }
        if (d.endStream()) complete(s);
        else if (d.flowLength() > bytes.length) s.taken(d.flowLength() - bytes.length);     // padding: nobody will take that out
    }

    private void windowUpdate(H2Frame.WindowUpdate w) throws H2Error {
        int id = w.streamId();
        if (id != 0 && ((id & 1) == 0 || id > lastStreamId)) {
            throw H2Error.connection(H2Error.PROTOCOL_ERROR, "WINDOW_UPDATE on an idle stream");
        }
        state.lock();
        try {
            if (id == 0) {
                boolean shut = connectionWindow <= 0;
                connectionWindow += w.increment();
                if (connectionWindow > MAX_WINDOW) throw H2Error.connection(H2Error.FLOW_CONTROL_ERROR, "window overflow");
                if (shut && connectionWindow > 0) windowOpened.signal();
            } else {
                Stream s = streams.get(id);
                if (s != null) {
                    s.sendWindow += w.increment();
                    if (s.sendWindow > MAX_WINDOW) throw new H2Error(H2Error.FLOW_CONTROL_ERROR, id, "window overflow");
                    if (s.sendWindow > 0) s.windowOpened.signal();
                }
            }
        } finally {
            state.unlock();
        }
    }

    private void settings(H2Frame.Settings settings) throws IOException, H2Error {
        if (settings.ack()) {
            spendNoise();
            return;
        }
        spendNoise();
        boolean smallerTable = false;
        long[] values = settings.values();
        for (int i = 0; i < values.length; i += 2) {
            if (values[i] == 0x1 && values[i + 1] < Hpack.DEFAULT_TABLE_SIZE) smallerTable = true;
            if (values[i] != 0x4) continue;
            state.lock();
            try {
                long delta = values[i + 1] - peerStreamWindow;
                peerStreamWindow = values[i + 1];
                for (Stream s : streams.values()) {
                    s.sendWindow += delta;
                    if (s.sendWindow > MAX_WINDOW) throw H2Error.connection(H2Error.FLOW_CONTROL_ERROR, "window overflow");
                    s.windowOpened.signal();
                }
            } finally {
                state.unlock();
            }
        }
        synchronized (outbox) {
            // we never use the peer's table, but its decoder still wants to hear that we respect the smaller size
            tableSizeUpdateDue |= smallerTable;
            enqueue(H2FrameWriter.settingsAck());
        }
        flush();
    }

    private void reset(H2Frame.Reset r) throws H2Error {
        int id = r.streamId();
        if ((id & 1) == 0 || id > lastStreamId) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "RST_STREAM on an idle stream");
        spendReset();
        forget(id, false);
    }

    // ---- streams

    private void complete(Stream s) throws IOException, H2Error {
        if (s.incoming != null) {
            if (s.contentLength >= 0 && s.contentLength != s.received) throw malformed(s.id, "body differs from content-length");
            s.remoteClosed = true;
            s.incoming.end();
            return;
        }
        byte[] body = s.body == null ? new byte[0] : s.body.toArray();
        if (s.contentLength >= 0 && s.contentLength != body.length) throw malformed(s.id, "body differs from content-length");
        s.remoteClosed = true;
        s.body = null;
        dispatch(s, request(s, body, null));
    }

    private Request request(Stream s, byte[] body, BodyStream incoming) {
        int q = s.target.indexOf('?');
        Request request = new Request(s.method, s.target, q < 0 ? s.target : s.target.substring(0, q),
                q < 0 ? null : s.target.substring(q + 1), false, s.headers, body, incoming, remote, tls);
        request.overHttp2();
        return request;
    }

    private void dispatch(Stream s, Request request) {
        s.dispatched = true;
        try {
            Thread.startVirtualThread(() -> handle(s, request));
        } catch (RuntimeException | Error e) {
            returned(s);
            throw e;
        }
    }

    /** Ends a stream because of something the client did. */
    private void refuse(int id, int code) throws IOException, H2Error {
        spendReset();
        forget(id, true);
        send(H2FrameWriter.reset(id, code));
    }

    /** Answers from the reading thread a request that no handler will see. */
    private void answer(Stream s, int status) throws IOException, H2Error {
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        HpackEncoder.field(block, ":status", Integer.toString(status));
        HpackEncoder.field(block, "content-length", "0");
        server.parseErrors.increment();
        sendHeaders(s.id, block.toByteArray(), true);
        if (s.remoteClosed) {
            forget(s.id, false);
        } else {
            spendReset();
            forget(s.id, true);
            send(H2FrameWriter.reset(s.id, H2Error.NO_ERROR));
        }
    }

    /** Takes a stream out; a handler that is still running keeps counting as work until it returns. */
    private void forget(int id, boolean byUs) {
        state.lock();
        try {
            over.put(id, byUs);
            Stream s = streams.remove(id);
            if (s != null) {
                s.reset = true;
                if (s.incoming != null) s.incoming.fail(400, "the client gave up the request in the middle of the body");
                if (!s.dispatched) release(s);
                s.windowOpened.signal();
                windowOpened.signalAll();
            }
        } finally {
            state.unlock();
        }
    }

    private Boolean remembered(int id) {
        state.lock();
        try {
            return over.get(id);
        } finally {
            state.unlock();
        }
    }

    private void release(Stream s) {
        state.lock();
        try {
            if (s.released) return;
            s.released = true;
            if (s.dispatched) {
                s.sending = true;
                sending++;                       // before it stops counting as work: the sweeper looks without the lock
            } else {
                s.share.close();
            }
            working--;
            if (s.largeWindow) largeWindows--;
            buffered -= s.buffered;
        } finally {
            state.unlock();
        }
    }

    /** The handler of this stream has returned, and what it had to send is written or in the hands of whoever writes. */
    private void returned(Stream s) {
        release(s);
        if (s.incoming != null) s.incoming.release();
        s.share.close();
        state.lock();
        try {
            if (s.sending) {                  // not if it was given up at the very moment it was handed to its handler
                s.sending = false;
                sending--;
                sent.signal();
            }
        } finally {
            state.unlock();
        }
    }

    /**
     * A stream stops counting as open when its last frame is queued. A client that does not read what it asked for could open
     * new ones for ever, each leaving a response in memory, so with too many of those we stop reading as well. They wait for
     * the socket only, never for something the client has yet to send us, and the write timeout ends that.
     */
    private void awaitSenders() {
        state.lock();
        try {
            while (sending >= cfg.maxConcurrentStreams && !closed) sent.awaitUninterruptibly();
        } finally {
            state.unlock();
        }
    }

    /** Our last frame of this stream is about to be written: it stops counting before the client can see that and open another. */
    private void finish(Stream s) {
        state.lock();
        try {
            if (streams.remove(s.id) != null) over.put(s.id, s.incoming != null && !s.remoteClosed);     // the rest of its body is ignored
            release(s);
        } finally {
            state.unlock();
        }
    }

    // ---- responses, on the stream's own thread

    private void handle(Stream s, Request request) {
        try {
            if (s.reset || closed) return;
            long start = cfg.listener != null ? System.nanoTime() : 0;
            Response response = server.sender.respond(request);
            if (response.socket() != null) {                       // no WebSocket over HTTP/2 (RFC 8441) yet
                response = new Response().status(426).text("WebSocket needs HTTP/1.1");
            }
            Response sent = response;
            if (s.incoming != null) s.incoming.responding();
            try {
                respond(s, request, sent);
                // the whole answer is out, and nobody will read the rest: RFC 9113, 8.1
                if (s.incoming != null && !s.remoteClosed && !s.reset) send(H2FrameWriter.reset(s.id, H2Error.NO_ERROR));
            } finally {
                if (cfg.listener != null) server.notifyCompleted(request, sent.status(), System.nanoTime() - start);
            }
        } catch (Throwable e) {                   // an Error of a BodyWriter too, or the client would wait for the rest for ever
            LOG.log(e instanceof IOException ? System.Logger.Level.DEBUG : System.Logger.Level.WARNING,
                    "response for " + request + " was not sent: " + e);
            if (!s.reset && !closed) giveUp(s, H2Error.INTERNAL_ERROR);
        } finally {
            lastActive = System.nanoTime();
            returned(s);
        }
    }

    private void respond(Stream s, Request request, Response response) throws IOException {
        if (s.reset) throw new IOException("the stream is gone");       // nothing may follow a reset
        int status = response.status();
        boolean head = request.method() == Method.HEAD;
        boolean bodiless = status == 204 || status == 304;
        boolean streamed = response.streamWriter() != null && !bodiless;
        boolean file = response.file() != null && !bodiless;
        long length = bodiless ? -1 : streamed ? response.streamLength() : file ? response.fileLength() : response.body().length;
        byte[] block = block(response, length);

        if (head || bodiless || !streamed && length == 0) {
            finish(s);
            sendHeaders(s.id, block, true);
        } else if (streamed) {
            sendHeaders(s.id, block, false);
            Body body = new Body(s, length);
            server.writeBody(response, body);
            body.end();
        } else if (file) {
            FileChannel channel = ResponseSender.open(response.file(), length);     // before the headers: there is another answer to give
            if (channel == null) {
                respond(s, request, ResponseSender.failure());
                return;
            }
            try (channel) {
                sendHeaders(s.id, block, false);
                ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
                for (long at = 0; at < length; ) {
                    buffer.clear().limit((int) Math.min(CHUNK, length - at));
                    int n = channel.read(buffer, at);
                    if (n < 0) throw new IOException("file shrank while being sent");
                    at += n;
                    sendData(s, buffer.array(), 0, n, at == length);
                }
            }
        } else {
            byte[] body = response.body();
            if (body.length <= CHUNK && reserve(s, body.length)) {   // the common case: one write for both frames
                finish(s);
                synchronized (outbox) {
                    enqueue(H2FrameWriter.response(s.id, prefixed(block), body, CHUNK));
                }
                flush();
            } else {
                sendHeaders(s.id, block, false);
                sendData(s, body, 0, body.length, true);
            }
        }
    }

    private static byte[] block(Response response, long length) {
        ByteArrayOutputStream block = new ByteArrayOutputStream(128);
        HpackEncoder.field(block, ":status", Integer.toString(response.status()));
        Headers headers = response.headers();
        boolean date = false;
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.nameAt(i);
            switch (name) {
                case "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "content-length" -> { }
                default -> {
                    date |= name.equals("date");
                    HpackEncoder.field(block, name, headers.valueAt(i));
                }
            }
        }
        if (!date) {
            byte[] line = HttpDate.headerLine();                     // "date: ...\r\n"
            HpackEncoder.field(block, "date", new String(line, 6, line.length - 8, StandardCharsets.US_ASCII));
        }
        if (length >= 0) HpackEncoder.field(block, "content-length", Long.toString(length));
        return block.toByteArray();
    }

    /** The stream a {@link BodyWriter} sees: DATA frames as the windows allow. */
    private final class Body extends OutputStream {
        private final Stream stream;
        private final long declared;
        private final byte[] buffer = new byte[CHUNK];
        private int n;
        private long written;
        private volatile boolean ended;

        Body(Stream stream, long declared) {
            this.stream = stream;
            this.declared = declared;
        }

        @Override public void write(int b) throws IOException { write(new byte[] {(byte) b}, 0, 1); }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            // somebody kept the stream after its writer returned: DATA after the end is an error that costs the whole connection
            if (ended) throw new IOException("the response has ended");
            written += len;
            if (declared >= 0 && written > declared) throw new IOException("more than the declared " + declared + " bytes written");
            while (len > 0) {
                int take = Math.min(len, buffer.length - n);
                System.arraycopy(b, off, buffer, n, take);
                n += take;
                off += take;
                len -= take;
                if (n == buffer.length) flush();
            }
        }

        @Override public void flush() throws IOException {
            if (n > 0) sendData(stream, buffer, 0, n, false);
            n = 0;
        }

        void end() throws IOException {
            if (declared >= 0 && written != declared) throw new IOException("declared " + declared + " bytes but wrote " + written);
            ended = true;
            sendData(stream, buffer, 0, n, true);
            n = 0;
        }
    }

    private boolean reserve(Stream s, int length) {
        state.lock();
        try {
            if (s.sendWindow < length || connectionWindow < length) return false;
            s.sendWindow -= length;
            connectionWindow -= length;
            return true;
        } finally {
            state.unlock();
        }
    }

    /**
     * Sends all of it, waiting for window. A client that makes us wait for the write timeout before it has let another
     * {@link #CHUNK} through loses the stream: granting a byte now and then does not keep it.
     */
    private void sendData(Stream s, byte[] bytes, int offset, int length, boolean endStream) throws IOException {
        if (length == 0 && !endStream) return;
        do {
            int n = 0;
            boolean stalled = false;
            state.lock();
            try {
                while (true) {
                    if (closed || s.reset) throw new IOException("the stream is gone");
                    if (length == 0) break;
                    n = (int) Math.min(Math.min(length, CHUNK), Math.min(s.sendWindow, connectionWindow));
                    if (n > 0) break;
                    long left = cfg.writeTimeoutNanos - s.waited;
                    if (left <= 0) {
                        stalled = true;
                        break;
                    }
                    long since = System.nanoTime();
                    if (s.sendWindow > 0) {
                        windowOpened.awaitNanos(left);
                    } else {
                        if (connectionWindow > 0) windowOpened.signal();     // woken for a window it cannot use: somebody else may
                        s.windowOpened.awaitNanos(left);
                    }
                    s.waited += System.nanoTime() - since;
                }
                if (!stalled) {
                    s.sendWindow -= n;
                    connectionWindow -= n;
                    s.progress += n;
                    if (s.progress >= CHUNK) {
                        s.progress = 0;
                        s.waited = 0;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            } finally {
                if (connectionWindow > 0) windowOpened.signal();
                state.unlock();
            }
            if (stalled) {
                server.timeouts.increment();
                server.notifyTimedOut(remote, "write");
                giveUp(s, H2Error.CANCEL);
                throw new IOException("no flow control window within the write timeout");
            }
            boolean last = endStream && n == length;
            if (last) finish(s);
            send(H2FrameWriter.data(s.id, bytes, offset, n, last));
            offset += n;
            length -= n;
        } while (length > 0);
    }

    private void giveUp(Stream s, int code) {
        forget(s.id, true);
        try {
            send(H2FrameWriter.reset(s.id, code));
        } catch (IOException ignored) {
            // the connection is gone, and the stream with it
        }
    }

    // ---- writing

    private void send(ByteBuffer frames) throws IOException {
        enqueue(frames);
        flush();
    }

    private void enqueue(ByteBuffer frames) {
        queued.addAndGet(frames.remaining());
        outbox.add(frames);
    }

    /**
     * Sends what is queued, unless another thread is already doing that: it will take these frames too, and the caller does
     * not wait. So a busy connection needs far fewer system calls than it has responses, and a quiet one sends at once.
     * Only a queue grown past {@link #HIGH_WATER}, a client reading too slowly, makes callers wait.
     */
    private void flush() throws IOException {
        if (queued.get() > HIGH_WATER) {
            writing.lock();
            try {
                drain();
            } finally {
                writing.unlock();
            }
        }
        // looking again after letting go: something may have been added just as the last holder stopped
        while (!outbox.isEmpty() && writing.tryLock()) {
            try {
                if (working > 0) Thread.yield();      // other streams that are ready to run get to add theirs first
                drain();
            } finally {
                writing.unlock();
            }
        }
    }

    /** Caller holds {@code writing}. */
    private void drain() throws IOException {
        int length = 0;
        for (ByteBuffer next = outbox.poll(); next != null; next = outbox.poll()) {
            int n = next.remaining();
            queued.addAndGet(-n);
            if (length + n > pending.length) {
                toSocket(pending, 0, length);
                length = 0;
            }
            if (n > pending.length) {
                toSocket(next.array(), next.arrayOffset() + next.position(), n);
            } else {
                next.get(pending, length, n);
                length += n;
            }
        }
        if (length > 0) toSocket(pending, 0, length);
    }

    private void toSocket(byte[] bytes, int offset, int length) throws IOException {
        // the JDK closes a channel that an interrupted thread writes to, and this one belongs to all streams
        boolean interrupted = Thread.interrupted();
        writeStart = System.nanoTime();
        try {
            wakeups.write(out, bytes, offset, length);
        } catch (IOException e) {
            closed = true;
            abort.run();
            throw e;
        } finally {
            writeStart = 0;
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private byte[] prefixed(byte[] block) {
        if (!tableSizeUpdateDue) return block;
        tableSizeUpdateDue = false;
        byte[] with = new byte[block.length + 1];
        with[0] = 0x20;
        System.arraycopy(block, 0, with, 1, block.length);
        return with;
    }

    private void sendHeaders(int streamId, byte[] block, boolean endStream) throws IOException {
        synchronized (outbox) {          // the block that announces the table size has to be the first one queued after the ack
            enqueue(H2FrameWriter.headers(streamId, prefixed(block), endStream, CHUNK));
        }
        flush();
    }

    // ---- ending

    private void spendReset() throws H2Error {
        if (!resets.spend()) throw H2Error.connection(H2Error.ENHANCE_YOUR_CALM, "too many reset streams");
    }

    private void spendNoise() throws H2Error {
        if (!noise.spend()) throw H2Error.connection(H2Error.ENHANCE_YOUR_CALM, "too many control frames");
    }

    /** A connection error: say why, then read what is still coming so that closing does not wipe out the GOAWAY. */
    private void fail(int code, String why) {
        LOG.log(System.Logger.Level.DEBUG, "HTTP/2 connection with {0} ended: {1}", remote, why);
        server.parseErrors.increment();
        closed = true;
        signal();
        closingSince = System.nanoTime();
        try {
            enqueue(H2FrameWriter.goAway(lastStreamId, code));
            writing.lock();                 // not left to another thread: the socket is closed soon after this returns
            try {
                drain();
            } finally {
                writing.unlock();
            }
            byte[] rest = new byte[CHUNK];
            for (int left = 64 * 1024; left > 0; ) {
                int n = in.read(rest);
                if (n < 0) break;
                left -= n;
            }
        } catch (IOException ignored) {
            // the sweeper or the client closed first
        }
    }

    private void signal() {
        state.lock();
        try {
            windowOpened.signalAll();
            sent.signalAll();
            for (Stream s : streams.values()) {
                s.windowOpened.signal();
                if (closed && s.incoming != null) s.incoming.fail(400, "the connection was closed in the middle of the body");
            }
        } finally {
            state.unlock();
        }
    }

    /** Sweeper thread. Anything that writes goes to a thread of its own, as writing can block. */
    @Override public void sweep(long now) {
        long since = closingSince;
        if (since != 0) {
            if (now - since > TimeUnit.SECONDS.toNanos(1)) abort();
            return;
        }
        long write = writeStart;
        if (write != 0 && now - write > cfg.writeTimeoutNanos) {
            cut("write");
            return;
        }
        long frame = reader.frameStartedNanos();
        if (!prefaceSeen && now - startedAt > cfg.headerTimeoutNanos || frame != 0 && now - frame > cfg.headerTimeoutNanos) {
            cut("header");
            return;
        }
        for (Stream s : streams.values()) {
            if (!s.remoteClosed && !s.reset && !s.dispatched && now - s.openedAt > cfg.bodyTimeoutNanos) {
                server.timeouts.increment();
                server.notifyTimedOut(remote, "body");
                s.reset = true;
                Thread.startVirtualThread(() -> giveUp(s, H2Error.CANCEL));
            }
        }
        // a last frame that is still being written is work too: closing now would cut it off
        boolean idle = working == 0 && sending == 0 && outbox.isEmpty() && !writing.isLocked();
        boolean expired = idle && now - lastActive > cfg.idleTimeoutNanos;
        if (server.isDraining() && !goingAway || expired) {
            goingAway = true;
            Thread.startVirtualThread(() -> {
                try {
                    send(H2FrameWriter.goAway(lastStreamId, H2Error.NO_ERROR));
                } catch (IOException ignored) {
                    abort();
                }
                if (expired) closingSince = System.nanoTime();
            });
        } else if (goingAway && idle) {
            closingSince = now;
        }
    }

    private void cut(String phase) {
        server.timeouts.increment();
        server.notifyTimedOut(remote, phase);
        abort();
    }

    @Override public void abort() {
        closed = true;
        abort.run();
        signal();
    }
}
