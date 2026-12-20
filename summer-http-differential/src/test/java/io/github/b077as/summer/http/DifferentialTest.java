package io.github.b077as.summer.http;

import org.eclipse.jetty.http.HttpCompliance;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Request smuggling is two parsers disagreeing about where a request ends. Every input here is a hostile candidate followed by a
 * normal {@code GET /next}. For each other parser we compare the SEQUENCE of requests it delivers with Summer's:
 * <ul>
 *   <li><b>agree</b>: same sequence;</li>
 *   <li><b>Summer stricter</b>: Summer rejects what the other accepts (expected, we reject ambiguity);</li>
 *   <li><b>Summer lenient</b>: Summer accepts what the other rejects (reviewed below);</li>
 *   <li><b>DESYNC</b>: both deliver requests, but different ones: the dangerous class, must be zero.</li>
 * </ul>
 * A report is written to {@code target/differential-report.md}.
 */
class DifferentialTest {
    static final byte[] TRAILER = "GET /next HTTP/1.1\r\nHost: t\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);

    /** Hand-written vectors from the public desync literature and from this project's own parser table. */
    static final String[] VECTORS = {
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: x\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: xchunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding : chunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding:\tchunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding:\r\n chunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\n Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked, identity\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: identity, chunked\r\n\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX-Trailer: GET /evil HTTP/1.1\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n5;ext=1\r\nhello\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n5\nhello\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n0x5\r\nhello\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n-5\r\nhello\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\nFFFFFFFFFFFFFFFF\r\nhello\r\n0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhelloXX0\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nContent-Length: 5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\nhello!",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5, 5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: +5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 05\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 0x5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length : 5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5 \r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length:\t5\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 18446744073709551621\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\n\r\nhelloGET /evil HTTP/1.1\r\nHost: t\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 100\r\n\r\nshort",
            "GET /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\n\r\nhello",
            "GET /a HTTP/1.1\nHost: t\n\n",
            "GET /a HTTP/1.1\r\nHost: t\nX: y\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\rX: y\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\n X: folded\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nX: a\r\n\tb\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost : t\r\n\r\n",
            "GET /a HTTP/1.1\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nHost: u\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t u\r\n\r\n",
            "GET  /a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a  HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET\t/a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a HTTP/1.1 \r\nHost: t\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\n\r\n\r\n",
            "\r\nGET /a HTTP/1.1\r\nHost: t\r\n\r\n",
            "\r\n\r\nGET /a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a\u0000b HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nX: a\u0000b\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nX: a\u0001b\r\n\r\n",
            "GET /a\u00e9 HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a#frag HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET http://t/a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET http://other/a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET //evil/a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a HTTP/1.0\r\n\r\n",
            "GET /a HTTP/1.0\r\nConnection: keep-alive\r\n\r\n",
            "GET /a HTTP/1.2\r\nHost: t\r\n\r\n",
            "GET /a HTTP/2.0\r\nHost: t\r\n\r\n",
            "GET /a HTTP/0.9\r\nHost: t\r\n\r\n",
            "GET /a\r\n\r\n",
            "get /a HTTP/1.1\r\nHost: t\r\n\r\n",
            "FOO /a HTTP/1.1\r\nHost: t\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nExpect: 100-continue\r\n\r\n",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello",
            "POST /a HTTP/1.1\r\nHost: t\r\nContent-Length: 0\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nX_Under_score: 1\r\n\r\n",
            "GET /a HTTP/1.1\r\nHost: t\r\nX-Dup: 1\r\nX-Dup: 2\r\n\r\n",
    };

    static final List<String> SEEDS = ParserFuzzTestSeeds.SEEDS;

    record Case(String origin, byte[] input) {}

    private static byte[] withTrailer(byte[] candidate) {
        byte[] all = Arrays.copyOf(candidate, candidate.length + TRAILER.length);
        System.arraycopy(TRAILER, 0, all, candidate.length, TRAILER.length);
        return all;
    }

    static List<Case> corpus(int fuzzCases) {
        List<Case> cases = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String v : VECTORS) if (seen.add(v)) cases.add(new Case("vector", withTrailer(v.getBytes(StandardCharsets.ISO_8859_1))));
        Random rnd = new Random(0xD1FFL);
        while (cases.size() < VECTORS.length + fuzzCases) {
            byte[] cand = ParserFuzzTestSeeds.mutate(rnd, SEEDS.get(rnd.nextInt(SEEDS.size())).getBytes(StandardCharsets.ISO_8859_1), 1 + rnd.nextInt(3));
            if (seen.add(new String(cand, StandardCharsets.ISO_8859_1))) cases.add(new Case("fuzz", withTrailer(cand)));
        }
        return cases;
    }

    enum Kind { AGREE, SUMMER_STRICTER, SUMMER_LENIENT, DESYNC, BENIGN_PREFIX }

    /** Compares Summer's verdict with another parser's. */
    static Kind classify(Adapters.Verdict s, Adapters.Verdict o) {
        if (s.accepted().equals(o.accepted())) return Kind.AGREE;
        if (s.accepted().isEmpty() && !o.accepted().isEmpty()) return Kind.SUMMER_STRICTER;
        if (!s.accepted().isEmpty() && o.accepted().isEmpty()) return Kind.SUMMER_LENIENT;
        if (s.accepted().isEmpty()) return Kind.AGREE;                 // both rejected everything
        int common = Math.min(s.accepted().size(), o.accepted().size());
        if (s.accepted().subList(0, common).equals(o.accepted().subList(0, common))) return Kind.BENIGN_PREFIX;   // one stopped earlier (close, stricter later bytes)
        return Kind.DESYNC;
    }

    @Test void noParserDisagreementAboutWhereARequestEnds() throws Exception {
        int fuzz = Integer.getInteger("summer.differential.cases", 40000);
        List<Case> corpus = corpus(fuzz);
        List<Adapters.Parser> others = List.of(new Adapters.Netty(),
                new Adapters.Jetty("jetty-rfc9110", HttpCompliance.RFC9110), new Adapters.Jetty("jetty-strict", HttpCompliance.STRICT));
        Map<String, EnumMap<Kind, Integer>> counts = new TreeMap<>();
        Map<String, List<String>> examples = new TreeMap<>();
        Map<String, Integer> lenientByStatus = new TreeMap<>();
        for (Adapters.Parser p : others) counts.put(p.name(), new EnumMap<>(Kind.class));

        Adapters.Summer summer = new Adapters.Summer(0), drip = new Adapters.Summer(1), chunky = new Adapters.Summer(7);
        {
            for (Case c : corpus) {
                Adapters.Verdict sv = summer.run(c.input());
                // framing must not depend on how the bytes are sliced
                assertEquals(sv, drip.run(c.input()), "one byte at a time differs from whole: " + show(c.input()));
                assertEquals(sv, chunky.run(c.input()), "7-byte fragments differ from whole: " + show(c.input()));
                for (Adapters.Parser p : others) {
                    Adapters.Verdict ov = p.run(c.input());
                    Kind k = classify(sv, ov);
                    counts.get(p.name()).merge(k, 1, Integer::sum);
                    if (k == Kind.DESYNC || k == Kind.SUMMER_LENIENT || (k == Kind.SUMMER_STRICTER && c.origin().equals("vector"))) {
                        List<String> ex = examples.computeIfAbsent(p.name() + " " + k, x -> new ArrayList<>());
                        if (ex.size() < 25) ex.add(c.origin() + ": " + show(c.input()) + "\n      summer=" + sv + "\n      " + p.name() + "=" + ov);
                    }
                }
            }
        }

        StringBuilder md = new StringBuilder("# Differential test report\n\n" + corpus.size() + " inputs (" + VECTORS.length + " hand-written vectors + fuzz mutations), each followed by `GET /next`.\n\n");
        md.append("| parser | agree | benign prefix | Summer stricter | Summer lenient | DESYNC |\n|---|---:|---:|---:|---:|---:|\n");
        for (var e : counts.entrySet()) {
            EnumMap<Kind, Integer> m = e.getValue();
            md.append("| ").append(e.getKey()).append(" | ").append(m.getOrDefault(Kind.AGREE, 0)).append(" | ").append(m.getOrDefault(Kind.BENIGN_PREFIX, 0))
              .append(" | ").append(m.getOrDefault(Kind.SUMMER_STRICTER, 0)).append(" | ").append(m.getOrDefault(Kind.SUMMER_LENIENT, 0)).append(" | ").append(m.getOrDefault(Kind.DESYNC, 0)).append(" |\n");
        }
        for (var e : examples.entrySet()) {
            md.append("\n## ").append(e.getKey()).append("\n\n```\n");
            for (String s : e.getValue()) md.append(s).append("\n");
            md.append("```\n");
        }
        Path report = Path.of("target", "differential-report.md");
        Files.createDirectories(report.getParent());
        Files.writeString(report, md.toString());
        System.out.println(md.substring(0, Math.min(md.length(), 1500)));

        for (var e : counts.entrySet()) {
            assertEquals(0, e.getValue().getOrDefault(Kind.DESYNC, 0), e.getKey() + ": parsers disagree about request boundaries; see target/differential-report.md\n" + examples.get(e.getKey() + " DESYNC"));
            // Leniency is allowed to exist only on purpose: today there is none, so any new one is a regression to review (add it to an allowlist with a reason).
            assertEquals(0, e.getValue().getOrDefault(Kind.SUMMER_LENIENT, 0), e.getKey() + ": Summer accepts what this parser rejects; see target/differential-report.md\n" + examples.get(e.getKey() + " SUMMER_LENIENT"));
        }
    }

    static String show(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int c = x & 0xFF;
            if (c == '\r') sb.append("\\r"); else if (c == '\n') sb.append("\\n"); else if (c == '\t') sb.append("\\t");
            else if (c >= 0x20 && c < 0x7F) sb.append((char) c); else sb.append(String.format("\\x%02x", c));
        }
        String s = sb.toString();
        return s.endsWith("GET /next HTTP/1.1\\r\\nHost: t\\r\\n\\r\\n") ? s.substring(0, s.length() - "GET /next HTTP/1.1\\r\\nHost: t\\r\\n\\r\\n".length()) + " ⏎ GET /next…" : s;
    }
}
