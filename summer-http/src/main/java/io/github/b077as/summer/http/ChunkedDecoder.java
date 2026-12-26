package io.github.b077as.summer.http;

/**
 * Strict chunked-body decoder (RFC 9112 section 7.1). Intentionally narrower than the RFC: chunk extensions and trailer
 * fields are rejected with 400 (both are rarely used and are classic smuggling material). Chunk sizes are at most 8 hex digits.
 */
final class ChunkedDecoder {
    /** Where the data goes. */
    interface Sink {
        void append(byte[] src, int off, int n) throws ParseException;
    }

    private enum S { SIZE, SIZE_LF, DATA, DATA_CR, DATA_LF, LAST_CR, LAST_LF, DONE }

    private S state = S.SIZE;
    private long size;
    private int digits;
    private long remaining;

    boolean done() { return state == S.DONE; }

    /** Decodes from b[off..end) into sink; returns the index of the first byte not consumed. */
    int decode(byte[] b, int off, int end, Sink sink) throws ParseException {
        int pos = off;
        while (pos < end && state != S.DONE) {
            switch (state) {
                case SIZE -> {
                    int c = b[pos++];
                    int d = Character.digit(c, 16);
                    if (d >= 0 && c < 128) {
                        if (++digits > 8) throw new ParseException(400, "chunk size too long");
                        size = size * 16 + d;
                    } else if (c == '\r' && digits > 0) state = S.SIZE_LF;
                    else throw new ParseException(400, "invalid chunk size line");
                }
                case SIZE_LF -> {
                    if (b[pos++] != '\n') throw new ParseException(400, "bare CR in chunk size line");
                    if (size == 0) state = S.LAST_CR;
                    else { remaining = size; state = S.DATA; }
                }
                case DATA -> {
                    int take = (int) Math.min(remaining, end - pos);
                    sink.append(b, pos, take);
                    pos += take;
                    remaining -= take;
                    if (remaining == 0) state = S.DATA_CR;
                }
                case DATA_CR -> { if (b[pos++] != '\r') throw new ParseException(400, "missing CRLF after chunk data"); state = S.DATA_LF; }
                case DATA_LF -> { if (b[pos++] != '\n') throw new ParseException(400, "missing CRLF after chunk data"); state = S.SIZE; size = 0; digits = 0; }
                case LAST_CR -> { if (b[pos++] != '\r') throw new ParseException(400, "trailer fields are not accepted"); state = S.LAST_LF; }
                case LAST_LF -> { if (b[pos++] != '\n') throw new ParseException(400, "malformed end of chunked body"); state = S.DONE; }
                case DONE -> { }
            }
        }
        return pos;
    }
}
