package io.github.b077as.summer.http;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Serializes a {@link Response} (and canned error responses) to bytes. The engine, not the handler, decides framing and connection headers. */
final class ResponseWriter {
    private ResponseWriter() {}

    /** How the body of this response is delimited on the wire. */
    enum Framing { FIXED, CHUNKED, CLOSE_DELIMITED, NONE }

    /** @return {head, body} buffers ready for a gathering write (body omitted for HEAD, 204, 304) */
    static ByteBuffer[] serialize(Response r, Method requestMethod, boolean keepAlive, boolean requestHttp10) {
        int status = r.status();
        boolean noBody = status == 204 || status == 304 || requestMethod == Method.HEAD;
        byte[] body = r.body();
        ByteBuffer head = head(r, (status == 204 || status == 304) ? Framing.NONE : Framing.FIXED, body.length, keepAlive, requestHttp10);
        if (noBody || body.length == 0) return new ByteBuffer[]{head};
        return new ByteBuffer[]{head, ByteBuffer.wrap(body)};
    }

    /** Builds the status line and header block. {@code length} is used for FIXED framing only. */
    static ByteBuffer head(Response r, Framing framing, long length, boolean keepAlive, boolean requestHttp10) {
        int status = r.status();
        Headers h = r.headers();
        byte[] head = new byte[256 + h.size() * 48];
        int n = put(head, 0, statusLine(status));
        boolean hasDate = false;
        for (int i = 0; i < h.size(); i++) {
            String name = h.nameAt(i);
            if (name.equals("date")) hasDate = true;
            head = ensure(head, n, name.length() + h.valueAt(i).length() + 4);
            n = putAscii(head, n, name);
            head[n++] = ':'; head[n++] = ' ';
            n = putLatin1(head, n, h.valueAt(i));
            head[n++] = '\r'; head[n++] = '\n';
        }
        head = ensure(head, n, 160);
        if (!hasDate) n = put(head, n, HttpDate.headerLine());
        switch (framing) {
            case FIXED -> {
                n = put(head, n, CONTENT_LENGTH);
                n = putAscii(head, n, Long.toString(length));
                head[n++] = '\r'; head[n++] = '\n';
            }
            case CHUNKED -> n = put(head, n, CHUNKED);
            case CLOSE_DELIMITED, NONE -> { }
        }
        if (!keepAlive) n = put(head, n, CLOSE);
        else if (requestHttp10) n = put(head, n, KEEP_ALIVE);
        head[n++] = '\r'; head[n++] = '\n';
        return ByteBuffer.wrap(head, 0, n);
    }

    private static final byte[] CHUNKED = "transfer-encoding: chunked\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CLOSE = "connection: close\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KEEP_ALIVE = "connection: keep-alive\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CONTENT_LENGTH = "content-length: ".getBytes(StandardCharsets.US_ASCII);

    /** A bodiless error answer that closes the connection. */
    static byte[] error(int status) {
        return ("HTTP/1.1 " + status + " " + reason(status) + "\r\ncontent-length: 0\r\nconnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    static final byte[] CONTINUE = "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** By code, made when first needed. Two threads may both make one: they are equal. */
    private static final byte[][] STATUS_LINES = new byte[600][];

    private static byte[] statusLine(int status) {
        byte[] line = STATUS_LINES[status];
        if (line == null) STATUS_LINES[status] = line = statusLineOf(status);
        return line;
    }

    private static byte[] statusLineOf(int status) {
        return ("HTTP/1.1 " + status + " " + reason(status) + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    static String reason(int s) { return Status.reasonOf(s); }

    private static byte[] ensure(byte[] b, int n, int extra) { return n + extra <= b.length ? b : Arrays.copyOf(b, Math.max(b.length * 2, n + extra)); }
    private static int put(byte[] dst, int n, byte[] src) { System.arraycopy(src, 0, dst, n, src.length); return n + src.length; }
    private static int putAscii(byte[] dst, int n, String s) { for (int i = 0; i < s.length(); i++) dst[n++] = (byte) s.charAt(i); return n; }
    private static int putLatin1(byte[] dst, int n, String s) { return putAscii(dst, n, s); }
}
