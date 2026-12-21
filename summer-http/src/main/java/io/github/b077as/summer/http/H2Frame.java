package io.github.b077as.summer.http;

/** One frame as the connection sees it: checked, without padding, and with a header block put back together. */
sealed interface H2Frame {
    /** @param flowLength what the frame takes from the flow-control windows: the payload including padding */
    record Data(int streamId, byte[] data, int flowLength, boolean endStream) implements H2Frame { }

    /** HEADERS and every CONTINUATION after it; {@code block} is still HPACK encoded. */
    record HeaderBlock(int streamId, byte[] block, boolean endStream) implements H2Frame { }

    record Reset(int streamId, int code) implements H2Frame { }

    /** @param values identifier and value pairs, in order */
    record Settings(boolean ack, long[] values) implements H2Frame { }

    record Ping(boolean ack, byte[] payload) implements H2Frame { }

    record GoAway(int lastStreamId, int code) implements H2Frame { }

    record WindowUpdate(int streamId, int increment) implements H2Frame { }

    /** PRIORITY and unknown types: nothing to do, but the connection counts them. */
    record Ignored(int type, int streamId) implements H2Frame { }
}
