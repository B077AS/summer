package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/** Seeds and mutators for the differential corpus (same ideas as ParserFuzzTest in summer-http). */
final class ParserFuzzTestSeeds {
    private ParserFuzzTestSeeds() {}

    static final List<String> SEEDS = List.of(
            "GET / HTTP/1.1\r\nHost: example.com\r\n\r\n",
            "GET /a/b?c=d&e=f HTTP/1.1\r\nHost: example.com\r\nAccept: */*\r\nConnection: keep-alive\r\n\r\n",
            "POST /submit HTTP/1.1\r\nHost: h\r\nContent-Length: 17\r\n\r\n{\"a\":1,\"b\":[2,3]}",
            "POST /up HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
            "POST /up HTTP/1.1\r\nHost: h\r\nTransfer-Encoding: chunked\r\n\r\na\r\n0123456789\r\n3\r\nabc\r\n0\r\n\r\n",
            "OPTIONS * HTTP/1.1\r\nHost: h\r\n\r\n",
            "GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n");

    static final String[] TOKENS = {"\r\n", "\r", "\n", ":", " ", "\t", "\0", "\u00ff", "Content-Length", "Transfer-Encoding", "chunked", "Host", "Connection", "close",
            "HTTP/1.1", "HTTP/1.0", "GET", "POST", "//", "..", "?", "#", ",", ";", "0", "-1", "\r\n\r\n", "\r\n ", "\r\n\t",
            "Content-Length: 5\r\n", "Content-Length: 5\r\nContent-Length: 6\r\n", "Transfer-Encoding: chunked\r\n", "Transfer-Encoding: identity\r\n", "Host: x\r\n",
            "Connection: close\r\n", "X-A: b\r\n", " folded\r\n", "0\r\n\r\n", "5\r\nhello\r\n", "GET /evil HTTP/1.1\r\nHost: t\r\n\r\n"};

    static byte[] mutate(Random rnd, byte[] seed, int rounds) {
        byte[] b = seed.clone();
        for (int r = 0; r < rounds; r++) {
            if (rnd.nextInt(3) == 0) { b = mutateLines(rnd, b); continue; }
            switch (rnd.nextInt(6)) {
                case 0 -> { if (b.length > 0) b[rnd.nextInt(b.length)] ^= (byte) (1 << rnd.nextInt(8)); }
                case 1 -> { if (b.length > 0) b[rnd.nextInt(b.length)] = (byte) rnd.nextInt(256); }
                case 2 -> { if (b.length > 1) { int from = rnd.nextInt(b.length), len = 1 + rnd.nextInt(Math.min(8, b.length - from));
                            byte[] n = new byte[b.length - len]; System.arraycopy(b, 0, n, 0, from); System.arraycopy(b, from + len, n, from, b.length - from - len); b = n; } }
                case 3, 4 -> { byte[] t = TOKENS[rnd.nextInt(TOKENS.length)].getBytes(StandardCharsets.ISO_8859_1); int at = rnd.nextInt(b.length + 1);
                            byte[] n = new byte[b.length + t.length]; System.arraycopy(b, 0, n, 0, at); System.arraycopy(t, 0, n, at, t.length); System.arraycopy(b, at, n, at + t.length, b.length - at); b = n; }
                default -> { if (b.length > 2) { int i = rnd.nextInt(b.length), j = rnd.nextInt(b.length); byte t = b[i]; b[i] = b[j]; b[j] = t; } }
            }
        }
        return b;
    }

    static byte[] mutateLines(Random rnd, byte[] b) {
        List<String> lines = new java.util.ArrayList<>(Arrays.asList(new String(b, StandardCharsets.ISO_8859_1).split("(?<=\r\n)")));
        if (lines.size() < 2) return b;
        int i = rnd.nextInt(lines.size());
        switch (rnd.nextInt(3)) {
            case 0 -> lines.add(rnd.nextInt(lines.size() + 1), lines.get(i));
            case 1 -> lines.remove(i);
            default -> { int j = rnd.nextInt(lines.size()); String t = lines.get(i); lines.set(i, lines.get(j)); lines.set(j, t); }
        }
        return String.join("", lines).getBytes(StandardCharsets.ISO_8859_1);
    }
}
