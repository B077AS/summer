package io.github.b077as.summer.http;

import java.nio.ByteBuffer;

/** Builds the frames a server sends. Each method returns whole frames, to be written without others in between. */
final class H2FrameWriter {
    private H2FrameWriter() { }

    private static ByteBuffer head(ByteBuffer out, int length, int type, int flags, int streamId) {
        return out.put((byte) (length >>> 16)).put((byte) (length >>> 8)).put((byte) length).put((byte) type).put((byte) flags)
                .putInt(streamId);
    }

    private static ByteBuffer frame(int length, int type, int flags, int streamId) {
        return head(ByteBuffer.allocate(9 + length), length, type, flags, streamId);
    }

    /** HEADERS, followed by as many CONTINUATION frames as the peer's frame size makes necessary. */
    static ByteBuffer headers(int streamId, byte[] block, boolean endStream, int maxFrameSize) {
        int frames = Math.max(1, (block.length + maxFrameSize - 1) / maxFrameSize);
        ByteBuffer out = ByteBuffer.allocate(block.length + frames * 9);
        for (int at = 0, i = 0; i < frames; i++) {
            int length = Math.min(maxFrameSize, block.length - at);
            int flags = i == frames - 1 ? H2FrameReader.END_HEADERS : 0;
            if (i == 0 && endStream) flags |= H2FrameReader.END_STREAM;
            head(out, length, i == 0 ? H2FrameReader.HEADERS : H2FrameReader.CONTINUATION, flags, streamId).put(block, at, length);
            at += length;
        }
        return out.flip();
    }

    /** HEADERS and the one DATA frame of a whole small response, in one buffer. */
    static ByteBuffer response(int streamId, byte[] block, byte[] body, int maxFrameSize) {
        if (block.length > maxFrameSize) {
            ByteBuffer head = headers(streamId, block, false, maxFrameSize);
            return ByteBuffer.allocate(head.remaining() + 9 + body.length).put(head)
                    .put(data(streamId, body, 0, body.length, true)).flip();
        }
        ByteBuffer out = ByteBuffer.allocate(18 + block.length + body.length);
        head(out, block.length, H2FrameReader.HEADERS, H2FrameReader.END_HEADERS, streamId).put(block);
        return head(out, body.length, H2FrameReader.DATA, H2FrameReader.END_STREAM, streamId).put(body).flip();
    }

    /** One DATA frame; {@code length} is at most the peer's frame size. */
    static ByteBuffer data(int streamId, byte[] bytes, int offset, int length, boolean endStream) {
        return frame(length, H2FrameReader.DATA, endStream ? H2FrameReader.END_STREAM : 0, streamId).put(bytes, offset, length).flip();
    }

    static ByteBuffer reset(int streamId, int code) {
        return frame(4, H2FrameReader.RST_STREAM, 0, streamId).putInt(code).flip();
    }

    /** @param pairs identifier, value, identifier, value... */
    static ByteBuffer settings(int... pairs) {
        ByteBuffer out = frame(pairs.length * 3, H2FrameReader.SETTINGS, 0, 0);
        for (int i = 0; i < pairs.length; i += 2) out.putShort((short) pairs[i]).putInt(pairs[i + 1]);
        return out.flip();
    }

    static ByteBuffer settingsAck() { return frame(0, H2FrameReader.SETTINGS, H2FrameReader.ACK, 0).flip(); }

    static ByteBuffer pingAck(byte[] payload) { return frame(8, H2FrameReader.PING, H2FrameReader.ACK, 0).put(payload).flip(); }

    static ByteBuffer goAway(int lastStreamId, int code) {
        return frame(8, H2FrameReader.GOAWAY, 0, 0).putInt(lastStreamId).putInt(code).flip();
    }

    static ByteBuffer windowUpdate(int streamId, int increment) {
        return frame(4, H2FrameReader.WINDOW_UPDATE, 0, streamId).putInt(increment).flip();
    }
}
