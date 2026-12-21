package io.github.b077as.summer.http;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Reads what a client sends (RFC 9113 section 6) and refuses everything a frame can get wrong by itself. Whether a frame
 * fits the state of its stream is for the connection. A header block is only ever handed over whole and bounded, so
 * CONTINUATION frames cannot pile up.
 */
final class H2FrameReader {
    static final int DATA = 0x0;
    static final int HEADERS = 0x1;
    static final int PRIORITY = 0x2;
    static final int RST_STREAM = 0x3;
    static final int SETTINGS = 0x4;
    static final int PUSH_PROMISE = 0x5;
    static final int PING = 0x6;
    static final int GOAWAY = 0x7;
    static final int WINDOW_UPDATE = 0x8;
    static final int CONTINUATION = 0x9;

    static final int END_STREAM = 0x1;
    static final int ACK = 0x1;
    static final int END_HEADERS = 0x4;
    static final int PADDED = 0x8;
    static final int WITH_PRIORITY = 0x20;

    /** We never announce another SETTINGS_MAX_FRAME_SIZE than the initial one. */
    static final int MAX_FRAME_SIZE = 16_384;
    /** A block needs one CONTINUATION per 16 KB; many small or empty ones are an attack, not a client. */
    private static final int MAX_CONTINUATIONS = 16;

    private record Raw(int type, int flags, int streamId, byte[] payload) { }

    private final InputStream in;
    private final int maxBlockBytes;
    private final byte[] head = new byte[9];
    private volatile long startedNanos;

    H2FrameReader(InputStream in, int maxBlockBytes) {
        this.in = in;
        this.maxBlockBytes = maxBlockBytes;
    }

    /** When the frame or header block now being read began to arrive, or 0 between two. */
    long frameStartedNanos() { return startedNanos; }

    /** The next frame, or null if the client closed between two frames. */
    H2Frame next() throws IOException, H2Error {
        try {
            return read();
        } finally {
            startedNanos = 0;
        }
    }

    private H2Frame read() throws IOException, H2Error {
        Raw frame = raw();
        if (frame == null) return null;
        int id = frame.streamId();
        byte[] p = frame.payload();
        return switch (frame.type()) {
            case DATA -> {
                onStream(id);
                byte[] data = unpadded(frame, 0);
                yield new H2Frame.Data(id, data, p.length, (frame.flags() & END_STREAM) != 0);
            }
            case HEADERS -> {
                onStream(id);
                yield headers(frame);
            }
            case PRIORITY -> {
                onStream(id);
                if (p.length != 5) throw new H2Error(H2Error.FRAME_SIZE_ERROR, id, "PRIORITY is 5 octets");
                independent(p, 0, id);
                yield new H2Frame.Ignored(PRIORITY, id);
            }
            case RST_STREAM -> {
                onStream(id);
                length(p, 4);
                yield new H2Frame.Reset(id, int32(p, 0));
            }
            case SETTINGS -> settings(frame);
            case PUSH_PROMISE -> throw H2Error.connection(H2Error.PROTOCOL_ERROR, "a client cannot push");
            case PING -> {
                onConnection(id);
                length(p, 8);
                yield new H2Frame.Ping((frame.flags() & ACK) != 0, p);
            }
            case GOAWAY -> {
                onConnection(id);
                if (p.length < 8) throw H2Error.connection(H2Error.FRAME_SIZE_ERROR, "GOAWAY too short");
                yield new H2Frame.GoAway(int32(p, 0) & 0x7fffffff, int32(p, 4));
            }
            case WINDOW_UPDATE -> {
                length(p, 4);
                int increment = int32(p, 0) & 0x7fffffff;
                if (increment == 0) throw new H2Error(H2Error.PROTOCOL_ERROR, id, "window increment of 0");
                yield new H2Frame.WindowUpdate(id, increment);
            }
            case CONTINUATION -> throw H2Error.connection(H2Error.PROTOCOL_ERROR, "CONTINUATION without HEADERS");
            default -> new H2Frame.Ignored(frame.type(), id);
        };
    }

    private H2Frame headers(Raw first) throws IOException, H2Error {
        int id = first.streamId();
        boolean priority = (first.flags() & WITH_PRIORITY) != 0;
        byte[] fragment = unpadded(first, priority ? 5 : 0);
        if (priority) independent(first.payload(), (first.flags() & PADDED) != 0 ? 1 : 0, id);
        boolean endStream = (first.flags() & END_STREAM) != 0;
        if (fragment.length > maxBlockBytes) throw tooLarge();
        if ((first.flags() & END_HEADERS) != 0) return new H2Frame.HeaderBlock(id, fragment, endStream);
        ByteArrayOutputStream block = new ByteArrayOutputStream(fragment.length * 2);
        block.writeBytes(fragment);
        for (int count = 1; ; count++) {
            Raw more = raw();
            if (more == null) throw new EOFException("closed inside a header block");
            if (more.type() != CONTINUATION || more.streamId() != id) {
                throw H2Error.connection(H2Error.PROTOCOL_ERROR, "a header block was interrupted");
            }
            if (count > MAX_CONTINUATIONS || block.size() + more.payload().length > maxBlockBytes) throw tooLarge();
            block.writeBytes(more.payload());
            if ((more.flags() & END_HEADERS) != 0) return new H2Frame.HeaderBlock(id, block.toByteArray(), endStream);
        }
    }

    private static H2Error tooLarge() { return H2Error.connection(H2Error.ENHANCE_YOUR_CALM, "header block too large"); }

    private H2Frame settings(Raw frame) throws H2Error {
        onConnection(frame.streamId());
        byte[] p = frame.payload();
        boolean ack = (frame.flags() & ACK) != 0;
        if (ack && p.length != 0 || p.length % 6 != 0) throw H2Error.connection(H2Error.FRAME_SIZE_ERROR, "bad SETTINGS length");
        long[] values = new long[p.length / 3];
        for (int at = 0, i = 0; at < p.length; at += 6) {
            int key = (p[at] & 0xff) << 8 | p[at + 1] & 0xff;
            long value = int32(p, at + 2) & 0xffffffffL;
            if (key == 0x2 && value > 1) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "ENABLE_PUSH is 0 or 1");
            if (key == 0x4 && value > Integer.MAX_VALUE) throw H2Error.connection(H2Error.FLOW_CONTROL_ERROR, "window too large");
            if (key == 0x5 && (value < MAX_FRAME_SIZE || value > 0xffffff)) {
                throw H2Error.connection(H2Error.PROTOCOL_ERROR, "MAX_FRAME_SIZE out of range");
            }
            values[i++] = key;
            values[i++] = value;
        }
        return new H2Frame.Settings(ack, values);
    }

    /** The payload without its pad length, the {@code skip} octets after it, and the padding. */
    private static byte[] unpadded(Raw frame, int skip) throws H2Error {
        byte[] p = frame.payload();
        int from = 0;
        int padding = 0;
        if ((frame.flags() & PADDED) != 0) {
            if (p.length == 0) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "padded frame without a pad length");
            padding = p[0] & 0xff;
            from = 1;
        }
        from += skip;
        if (from + padding > p.length) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "padding longer than the frame");
        return from == 0 ? p : Arrays.copyOfRange(p, from, p.length - padding);
    }

    private Raw raw() throws IOException, H2Error {
        int first = in.read();
        if (first < 0) return null;
        if (startedNanos == 0) startedNanos = System.nanoTime();
        head[0] = (byte) first;
        int got = 1 + in.readNBytes(head, 1, 8);
        if (got < 9) throw new EOFException("closed inside a frame header");
        int length = (head[0] & 0xff) << 16 | (head[1] & 0xff) << 8 | head[2] & 0xff;
        // checked before anything is allocated
        if (length > MAX_FRAME_SIZE) throw H2Error.connection(H2Error.FRAME_SIZE_ERROR, "frame of " + length + " octets");
        byte[] payload = new byte[length];
        if (in.readNBytes(payload, 0, length) < length) throw new EOFException("closed inside a frame");
        return new Raw(head[3] & 0xff, head[4] & 0xff, int32(head, 5) & 0x7fffffff, payload);
    }

    private static int int32(byte[] b, int at) {
        return (b[at] & 0xff) << 24 | (b[at + 1] & 0xff) << 16 | (b[at + 2] & 0xff) << 8 | b[at + 3] & 0xff;
    }

    /** Priorities are ignored, but a stream that depends on itself is still an error (and the end of a lazy client). */
    private static void independent(byte[] p, int at, int id) throws H2Error {
        if ((int32(p, at) & 0x7fffffff) == id) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "a stream depends on itself");
    }

    private static void onStream(int id) throws H2Error {
        if (id == 0) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "this frame needs a stream");
    }

    private static void onConnection(int id) throws H2Error {
        if (id != 0) throw H2Error.connection(H2Error.PROTOCOL_ERROR, "this frame belongs to the connection");
    }

    private static void length(byte[] payload, int expected) throws H2Error {
        if (payload.length != expected) throw H2Error.connection(H2Error.FRAME_SIZE_ERROR, "wrong frame length");
    }
}
