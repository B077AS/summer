package io.github.b077as.summer.http;

/** An HTTP/2 error (RFC 9113 section 7): it ends one stream, or, with stream 0, the whole connection. */
final class H2Error extends Exception {
    private static final long serialVersionUID = 1L;

    static final int NO_ERROR = 0x0;
    static final int PROTOCOL_ERROR = 0x1;
    static final int INTERNAL_ERROR = 0x2;
    static final int FLOW_CONTROL_ERROR = 0x3;
    static final int STREAM_CLOSED = 0x5;
    static final int FRAME_SIZE_ERROR = 0x6;
    static final int REFUSED_STREAM = 0x7;
    static final int CANCEL = 0x8;
    static final int COMPRESSION_ERROR = 0x9;
    static final int ENHANCE_YOUR_CALM = 0xb;

    private final int code;
    private final int streamId;

    H2Error(int code, int streamId, String message) {
        super(message, null, false, false);
        this.code = code;
        this.streamId = streamId;
    }

    static H2Error connection(int code, String message) { return new H2Error(code, 0, message); }

    int code() { return code; }

    int streamId() { return streamId; }
}
