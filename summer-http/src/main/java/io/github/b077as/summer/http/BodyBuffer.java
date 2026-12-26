package io.github.b077as.summer.http;

import java.util.Arrays;

/** Growable body accumulator with a hard cap. Starts small and doubles, so a lying Content-Length cannot make us pre-allocate memory. */
final class BodyBuffer implements ChunkedDecoder.Sink {
    private static final byte[] EMPTY = new byte[0];
    private byte[] buf = EMPTY;
    private int len;
    private final int max;

    private final RequestMemory.Share share;

    BodyBuffer(int max) { this(max, new RequestMemory.Share(null)); }

    BodyBuffer(int max, RequestMemory.Share share) { this.max = max; this.share = share; }

    int length() { return len; }

    @Override public void append(byte[] src, int off, int n) throws ParseException {
        if ((long) len + n > max) throw new ParseException(413, "body too large");
        if (len + n > buf.length) {
            int size = (int) Math.min(Math.max(Math.max(len + n, buf.length * 2L), 512), max);
            if (!share.take(size - buf.length)) throw new ParseException(503, "too much request data in memory");
            try {
                buf = Arrays.copyOf(buf, size);
            } catch (OutOfMemoryError e) {
                share.free(size - buf.length);
                throw e;
            }
        }
        System.arraycopy(src, off, buf, len, n);
        len += n;
    }

    /** The body. Its length stays taken from the share. */
    byte[] toArray() {
        byte[] body = len == 0 ? EMPTY : (len == buf.length ? buf : Arrays.copyOf(buf, len));
        share.free(buf.length - len);
        return body;
    }

    /** Instead of {@link #toArray}, when the request is given up. */
    void discard() { share.free(buf.length); buf = EMPTY; len = 0; }
}
