package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Dependency-free mutation fuzzing of the two parsers. Deterministic (fixed seeds) so a failure reproduces; raise the work with
 * {@code -Dsummer.fuzz.rounds=5000000}. Properties, not examples:
 * <ul>
 *   <li>the only exception a parser may throw is {@link ParseException};</li>
 *   <li>a head that parses must parse identically when cut right after its end, and when garbage follows it (no look-ahead surprises);</li>
 *   <li>everything the parser accepts satisfies the safety invariants (no control characters, no CL+TE, one Host, known method...).</li>
 * </ul>
 */
class ParserFuzzTest {
    static final ServerConfig CFG = ServerConfig.builder().maxRequestLine(300).maxHeaderBytes(900).maxHeaderCount(12).maxBodyBytes(5000).build();
    static final int ROUNDS = Integer.getInteger("summer.fuzz.rounds", 400_000);

    static final List<String> SEEDS = List.of(
            "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "GET /a/b?c=d&e=f HTTP/1.1\r\nHost: example.com\r\nAccept: */*\r\nUser-Agent: fuzz\r\nConnection: keep-alive\r\n\r\n",
            "POST /submit HTTP/1.1\r\nHost: h\r\nContent-Type: application/json\r\nContent-Length: 17\r\n\r\n{\"a\":1,\"b\":[2,3]}",
            "POST /up HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            "GET http://example.com/x HTTP/1.1\r\nHost: example.com\r\nExpect: 100-continue\r\n\r\n",
            "OPTIONS * HTTP/1.1\r\nHost: h\r\n\r\n",
            "GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n");

    static final String[] TOKENS = {"\r\n", "\r", "\n", ":", " ", "\t", "\0", "\u00ff", "Content-Length", "Transfer-Encoding", "chunked", "Host",
            "Connection", "close", "Expect", "100-continue", "HTTP/1.1", "HTTP/1.0", "HTTP/2.0", "GET", "POST", "CONNECT", "//", "%00", "%2e%2e", "..", "?", "#", "@",
            ",", ";", "0", "-1", "99999999999999999999", "\r\n\r\n", "\r\n ", "\r\n\t",
            "Content-Length: 5\r\n", "Content-Length: 5\r\nContent-Length: 5\r\n", "Content-Length: 5\r\nContent-Length: 6\r\n", "Transfer-Encoding: chunked\r\n",
            "Host: x\r\n", "Host: y\r\nHost: y\r\n", "Connection: close\r\n", "Connection: keep-alive\r\n", "Expect: 100-continue\r\n", "X-A: b\r\n", " folded\r\n"};

    @Test void headParserOnlyEverThrowsParseExceptionAndAcceptsOnlySafeHeads() {
        Random rnd = new Random(0xC0FFEEL);
        int accepted = 0, rejected = 0, incomplete = 0;
        for (int i = 0; i < ROUNDS; i++) {
            byte[] input = mutate(rnd, SEEDS.get(rnd.nextInt(SEEDS.size())).getBytes(StandardCharsets.ISO_8859_1), 1 + rnd.nextInt(4));
            ParsedHead h = new ParsedHead();
            int n;
            try {
                n = Http1Parser.parseHead(input, 0, input.length, CFG, h);
            } catch (ParseException e) {
                assertTrue(e.status >= 400 && e.status < 600, "status " + e.status + " for " + show(input));
                rejected++;
                continue;
            } catch (Throwable t) {
                fail("parser threw " + t + " for " + show(input), t);
                return;
            }
            if (n == 0) { incomplete++; continue; }
            accepted++;
            assertTrue(n > 0 && n <= input.length, show(input));
            assertEquals(n, h.length);
            checkInvariants(h, input);

            // idempotent when the input is cut right after the head ...
            ParsedHead cut = new ParsedHead();
            assertDoesNotThrowParse(input, n, cut, show(input));
            assertEquals(n, cut.length, "cut at head end: " + show(input));
            // ... and when garbage follows it
            byte[] longer = Arrays.copyOf(input, input.length + 32);
            rnd.nextBytes(Arrays.copyOfRange(longer, input.length, longer.length));
            for (int k = input.length; k < longer.length; k++) longer[k] = (byte) rnd.nextInt(256);
            ParsedHead more = new ParsedHead();
            assertDoesNotThrowParse(longer, longer.length, more, show(input));
            assertEquals(n, more.length, "trailing garbage must not change the head: " + show(input));
            assertEquals(h.method, more.method);
            assertEquals(h.target, more.target);
        }
        // the corpus must actually exercise all three outcomes, or the fuzzer proves nothing
        assertTrue(accepted > ROUNDS / 100, "accepted " + accepted);
        assertTrue(rejected > ROUNDS / 10, "rejected " + rejected);
        assertTrue(incomplete > 0, "incomplete " + incomplete);
    }

    private static void assertDoesNotThrowParse(byte[] b, int len, ParsedHead out, String ctx) {
        try { Http1Parser.parseHead(b, 0, len, CFG, out); } catch (ParseException e) { fail("re-parse rejected an accepted head (" + e.getMessage() + "): " + ctx); }
    }

    private static void checkInvariants(ParsedHead h, byte[] input) {
        String ctx = show(input);
        assertNotNull(h.method, ctx);
        assertTrue(h.rawPath.startsWith("/") || h.rawPath.equals("*"), "path " + h.rawPath + " for " + ctx);
        assertFalse(h.target.indexOf('#') >= 0, ctx);
        for (int i = 0; i < h.target.length(); i++) { char c = h.target.charAt(i); assertTrue(c > 0x20 && c < 0x7F, "target char for " + ctx); }
        assertFalse(h.chunked && h.contentLength >= 0, "CL and TE both accepted: " + ctx);
        assertFalse(h.chunked && h.http10, ctx);
        assertTrue(h.contentLength <= CFG.maxBodyBytes, ctx);
        assertTrue(h.headers.size() <= CFG.maxHeaderCount, ctx);
        assertTrue(h.length <= CFG.maxHeaderBytes + 2, "head " + h.length + " bytes for " + ctx);
        int hosts = 0, lengths = 0;
        for (int i = 0; i < h.headers.size(); i++) {
            String name = h.headers.nameAt(i), value = h.headers.valueAt(i);
            assertFalse(name.isEmpty(), ctx);
            for (int k = 0; k < name.length(); k++) {
                char c = name.charAt(k);
                assertTrue(HeaderChars.isTokenChar(c) && !(c >= 'A' && c <= 'Z'), "header name '" + name + "' for " + ctx);
            }
            for (int k = 0; k < value.length(); k++) {
                char c = value.charAt(k);
                assertTrue(c == '\t' || (c >= 0x20 && c != 0x7F), "control char in value of " + name + " for " + ctx);
            }
            assertEquals(value, value.strip().isEmpty() ? "" : value.replaceAll("^[ \t]+|[ \t]+$", ""), "untrimmed value for " + ctx);
            if (name.equals("host")) hosts++;
            if (name.equals("content-length")) lengths++;
        }
        assertTrue(hosts <= 1 && lengths <= 1, "duplicate Host/Content-Length accepted: " + ctx);
        if (!h.http10) assertEquals(1, hosts, "HTTP/1.1 without exactly one Host accepted: " + ctx);
        assertEquals(!h.closeToken && (h.http10 ? h.keepAliveToken : true), h.keepAlive, ctx);
    }

    @Test void chunkedDecoderOnlyEverThrowsParseExceptionAndNeverOverConsumes() {
        Random rnd = new Random(0xBADC0DEL);
        String[] seeds = {"5\r\nhello\r\n0\r\n\r\n", "a\r\n0123456789\r\n3\r\nabc\r\n0\r\n\r\n", "0\r\n\r\n", "1\r\nx\r\n1\r\ny\r\n1\r\nz\r\n0\r\n\r\n"};
        int done = 0, rejected = 0;
        for (int i = 0; i < ROUNDS; i++) {
            byte[] input = mutate(rnd, seeds[rnd.nextInt(seeds.length)].getBytes(StandardCharsets.ISO_8859_1), 1 + rnd.nextInt(3));
            ChunkedDecoder d = new ChunkedDecoder();
            BodyBuffer sink = new BodyBuffer(300);
            int pos = 0;
            try {
                while (pos < input.length && !d.done()) {
                    int end = Math.min(input.length, pos + 1 + rnd.nextInt(6));
                    int used = d.decode(input, pos, end, sink);
                    assertTrue(used >= pos && used <= end, "consumed " + used + " outside [" + pos + "," + end + "] for " + show(input));
                    if (!d.done()) assertEquals(end, used, "must consume all it is given until done: " + show(input));
                    pos = used;
                }
                if (d.done()) done++;
                assertTrue(sink.length() <= 300);
            } catch (ParseException e) {
                assertTrue(e.status == 400 || e.status == 413, "status " + e.status);
                rejected++;
            } catch (Throwable t) {
                fail("decoder threw " + t + " for " + show(input), t);
            }
        }
        assertTrue(done > 0 && rejected > ROUNDS / 20, "done " + done + " rejected " + rejected);
    }

    // ------------------------------------------------------------------ mutation

    static byte[] mutate(Random rnd, byte[] seed, int rounds) {
        byte[] b = seed.clone();
        for (int r = 0; r < rounds; r++) {
            if (rnd.nextInt(3) == 0) { b = mutateLines(rnd, b); continue; }
            switch (rnd.nextInt(8)) {
                case 0 -> { if (b.length > 0) b[rnd.nextInt(b.length)] ^= (byte) (1 << rnd.nextInt(8)); }                       // bit flip
                case 1 -> { if (b.length > 0) b[rnd.nextInt(b.length)] = (byte) rnd.nextInt(256); }                              // random byte
                case 2 -> { if (b.length > 1) { int from = rnd.nextInt(b.length), len = 1 + rnd.nextInt(Math.min(8, b.length - from));
                            byte[] n = new byte[b.length - len]; System.arraycopy(b, 0, n, 0, from); System.arraycopy(b, from + len, n, from, b.length - from - len); b = n; } }   // delete
                case 3, 4 -> { byte[] t = TOKENS[rnd.nextInt(TOKENS.length)].getBytes(StandardCharsets.ISO_8859_1); int at = rnd.nextInt(b.length + 1);   // insert token
                            byte[] n = new byte[b.length + t.length]; System.arraycopy(b, 0, n, 0, at); System.arraycopy(t, 0, n, at, t.length); System.arraycopy(b, at, n, at + t.length, b.length - at); b = n; }
                case 5 -> { if (b.length > 2) { int i = rnd.nextInt(b.length), j = rnd.nextInt(b.length); byte t = b[i]; b[i] = b[j]; b[j] = t; } }                 // swap
                case 6 -> { if (b.length > 4) { int from = rnd.nextInt(b.length), len = 1 + rnd.nextInt(Math.min(20, b.length - from)), at = rnd.nextInt(b.length + 1);   // duplicate a slice
                            byte[] n = new byte[b.length + len]; System.arraycopy(b, 0, n, 0, at); System.arraycopy(b, from, n, at, len); System.arraycopy(b, at, n, at + len, b.length - at); b = n; } }
                default -> { if (b.length > 1) b = Arrays.copyOf(b, 1 + rnd.nextInt(b.length)); }                                                                       // truncate
            }
        }
        return b;
    }

    /** Structure-aware: operate on whole CRLF-terminated lines (duplicate, drop, swap), where header-level bugs live. */
    static byte[] mutateLines(Random rnd, byte[] b) {
        String s = new String(b, StandardCharsets.ISO_8859_1);
        List<String> lines = new java.util.ArrayList<>(Arrays.asList(s.split("(?<=\r\n)")));
        if (lines.size() < 2) return b;
        int i = rnd.nextInt(lines.size());
        switch (rnd.nextInt(3)) {
            case 0 -> lines.add(rnd.nextInt(lines.size() + 1), lines.get(i));                                   // duplicate a line
            case 1 -> lines.remove(i);                                                                          // drop a line
            default -> { int j = rnd.nextInt(lines.size()); String t = lines.get(i); lines.set(i, lines.get(j)); lines.set(j, t); }   // swap
        }
        return String.join("", lines).getBytes(StandardCharsets.ISO_8859_1);
    }

    static String show(byte[] b) {
        StringBuilder sb = new StringBuilder("[");
        for (byte x : b) {
            int c = x & 0xFF;
            if (c == '\r') sb.append("\\r"); else if (c == '\n') sb.append("\\n"); else if (c == '\t') sb.append("\\t");
            else if (c >= 0x20 && c < 0x7F) sb.append((char) c); else sb.append(String.format("\\x%02x", c));
        }
        return sb.append(']').toString();
    }
}
