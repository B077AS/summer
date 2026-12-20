package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Framing must not depend on how TCP happens to slice the bytes. The same pipelined stream of mixed requests (no body, Content-Length,
 * chunked with random chunk sizes) is delivered whole and in random 1..N byte fragments with random pauses: the answers must be identical,
 * in order, and equal to what we computed locally.
 */
class FragmentationTest {
    private HttpServer server;

    @AfterEach void stop() { if (server != null) server.close(); }

    private record Case(byte[] wire, String expected) {}

    /** Handler answer: method, path, body length and CRC of the body. */
    private static final Handler DIGEST = x -> {
        CRC32 crc = new CRC32();
        crc.update(x.request().body());
        x.response().text(x.request().method() + " " + x.request().rawPath() + " " + x.request().body().length + " " + Long.toHexString(crc.getValue()));
    };

    private static Case randomRequest(Random rnd, int id) throws IOException {
        String path = "/r" + id + (rnd.nextBoolean() ? "?q=" + rnd.nextInt(1000) : "");
        String rawPath = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        int kind = rnd.nextInt(3);
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        if (kind == 0) {
            wire.write(("GET " + path + " HTTP/1.1\r\nHost: t\r\nX-Pad: " + "p".repeat(rnd.nextInt(200)) + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            return new Case(wire.toByteArray(), "GET " + rawPath + " 0 0");
        }
        byte[] body = new byte[rnd.nextInt(3000)];
        rnd.nextBytes(body);
        CRC32 crc = new CRC32();
        crc.update(body);
        String expected = "POST " + rawPath + " " + body.length + " " + Long.toHexString(crc.getValue());
        if (kind == 1) {
            wire.write(("POST " + path + " HTTP/1.1\r\nHost: t\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            wire.write(body);
        } else {
            wire.write(("POST " + path + " HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            int pos = 0;
            while (pos < body.length) {
                int n = Math.min(body.length - pos, 1 + rnd.nextInt(700));
                wire.write((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                wire.write(body, pos, n);
                wire.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                pos += n;
            }
            wire.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        return new Case(wire.toByteArray(), expected);
    }

    private List<String> run(byte[] stream, int expectedCount, Random fragmenter, int maxFragment) throws Exception {
        try (Raw c = new Raw(server.port())) {
            Thread sender = Thread.ofVirtual().start(() -> {
                try {
                    int pos = 0;
                    while (pos < stream.length) {
                        int n = maxFragment == 0 ? stream.length : Math.min(stream.length - pos, 1 + fragmenter.nextInt(maxFragment));
                        c.send(java.util.Arrays.copyOfRange(stream, pos, pos + n));
                        pos += n;
                        if (maxFragment > 1 && fragmenter.nextInt(150) == 0) Thread.sleep(1);   // Windows rounds sleep(1) up to ~15 ms: keep these rare
                    }
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            List<String> answers = new ArrayList<>();
            for (int i = 0; i < expectedCount; i++) answers.add(c.read().text());
            sender.join();
            return answers;
        }
    }

    @Test void answersAreIndependentOfHowTheBytesAreSliced() throws Exception {
        server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).loops(2).maxPipeline(1024).maxBodyBytes(100_000)
                .shutdownGrace(Duration.ofSeconds(2)).build(), DIGEST);
        for (long seed = 1; seed <= 3; seed++) {
            Random rnd = new Random(seed);
            int count = 25;
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < count; i++) { Case c = randomRequest(rnd, i); all.write(c.wire()); expected.add(c.expected()); }
            byte[] stream = all.toByteArray();

            assertEquals(expected, run(stream, count, null, 0), "seed " + seed + ": whole stream in one write");
            for (int maxFragment : new int[]{7, 64, 1500}) {
                assertEquals(expected, run(stream, count, new Random(seed * 31 + maxFragment), maxFragment), "seed " + seed + ", fragments up to " + maxFragment + " bytes");
            }
            // worst case, one byte per write, on a short prefix of the stream (every request kind appears in it)
            Random small = new Random(seed + 1000);
            ByteArrayOutputStream prefix = new ByteArrayOutputStream();
            List<String> prefixExpected = new ArrayList<>();
            for (int i = 0; i < 6; i++) { Case c = randomRequest(small, i); prefix.write(c.wire()); prefixExpected.add(c.expected()); }
            assertEquals(prefixExpected, run(prefix.toByteArray(), 6, new Random(seed), 1), "seed " + seed + ", one byte at a time");
        }
    }
}
