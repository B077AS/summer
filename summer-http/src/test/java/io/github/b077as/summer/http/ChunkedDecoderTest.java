package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ChunkedDecoderTest {
    private static String decode(String wire, int pieceSize) throws ParseException {
        ChunkedDecoder d = new ChunkedDecoder();
        BodyBuffer sink = new BodyBuffer(1000);
        byte[] b = wire.getBytes(StandardCharsets.ISO_8859_1);
        int pos = 0;
        while (pos < b.length && !d.done()) {
            int end = Math.min(b.length, pos + pieceSize);
            int used = d.decode(b, pos, end, sink);
            assertEquals(end, used, "decoder must consume everything it is given until done");
            pos = end;
        }
        assertTrue(d.done(), "not finished: " + wire);
        return new String(sink.toArray(), StandardCharsets.ISO_8859_1);
    }

    private static int status(String wire) {
        try { decode(wire, 1000); return 0; } catch (ParseException e) { return e.status; } catch (AssertionError e) { return -1; }
    }

    @Test void decodesWholeAndInPieces() throws Exception {
        String wire = "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        for (int piece : new int[]{1, 2, 3, 7, 1000}) assertEquals("hello world", decode(wire, piece), "piece size " + piece);
    }

    @Test void hexSizesAreCaseInsensitive() throws Exception {
        assertEquals("0123456789abcdef", decode("10\r\n0123456789abcdef\r\n0\r\n\r\n", 4));
        assertEquals("0123456789abcdef", decode("A\r\n0123456789\r\n6\r\nabcdef\r\n0\r\n\r\n", 4));
    }

    @Test void emptyBody() throws Exception { assertEquals("", decode("0\r\n\r\n", 1)); }

    @Test void stopsAtTheEndOfTheBody() throws Exception {
        ChunkedDecoder d = new ChunkedDecoder();
        byte[] b = "1\r\nx\r\n0\r\n\r\nGET /next".getBytes(StandardCharsets.ISO_8859_1);
        int used = d.decode(b, 0, b.length, new BodyBuffer(10));
        assertTrue(d.done());
        assertEquals("GET /next", new String(b, used, b.length - used, StandardCharsets.ISO_8859_1), "pipelined bytes must be left alone");
    }

    @Test void strictRejections() {
        assertEquals(400, status("5;ext=1\r\nhello\r\n0\r\n\r\n"), "chunk extensions");
        assertEquals(400, status("5\r\nhello\r\n0\r\nTrailer: x\r\n\r\n"), "trailer fields");
        assertEquals(400, status("\r\nhello\r\n0\r\n\r\n"), "empty size");
        assertEquals(400, status("g\r\nx\r\n0\r\n\r\n"), "non-hex size");
        assertEquals(400, status("-1\r\nx\r\n0\r\n\r\n"), "negative size");
        assertEquals(400, status("5\nhello\r\n0\r\n\r\n"), "bare LF after size");
        assertEquals(400, status("5\r\nhelloXX0\r\n\r\n"), "missing CRLF after data");
        assertEquals(400, status("123456789\r\n"), "size longer than 8 hex digits");
        assertEquals(400, status("0\r\nX"), "garbage after last chunk");
    }

    @Test void tooLargeBodyIs413() {
        assertEquals(413, status("3e9\r\n" + "x".repeat(1001) + "\r\n0\r\n\r\n"));
    }
}
