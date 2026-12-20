package io.github.b077as.summer.http;

import java.util.Arrays;

/** Growable body accumulator with a hard cap. Starts small and doubles, so a lying Content-Length cannot make us pre-allocate memory. */
final class BodyBuffer {
    private static final byte[] EMPTY = new byte[0];
    private byte[] buf = EMPTY;
    private int len;
    private final int max;

    BodyBuffer(int max) { this.max = max; }

    int length() { return len; }

    void append(byte[] src, int off, int n) throws ParseException {
        if ((long) len + n > max) throw new ParseException(413, "body too large");
        if (len + n > buf.length) buf = Arrays.copyOf(buf, Math.min(Math.max(Math.max(len + n, buf.length * 2), 512), max));
        System.arraycopy(src, off, buf, len, n);
        len += n;
    }

    byte[] toArray() { return len == 0 ? EMPTY : (len == buf.length ? buf : Arrays.copyOf(buf, len)); }
}
