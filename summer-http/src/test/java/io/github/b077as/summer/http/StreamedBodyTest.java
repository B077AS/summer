package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Bodies larger than {@code maxBodyBytes}, read by the handler while they arrive: over HTTP/1.1, TLS and HTTP/2. */
class StreamedBodyTest {
    private static final int KB = 1024;
    private static final int MB = 1024 * KB;
    @TempDir static Path dir;
    private static TestCerts certs;

    private final CountDownLatch go = new CountDownLatch(1);
    private final AtomicInteger called = new AtomicInteger();
    private final AtomicReference<Throwable> thrown = new AtomicReference<>();
    private HttpServer server;

    @BeforeAll static void setUp() throws Exception { certs = TestCerts.create(dir); }

    @AfterEach void stop() {
        go.countDown();
        if (server != null) server.close();
    }

    /** /up reads it all, /half stops early, /no answers at once, /late waits first, /whole wants it in memory. The rest takes nothing large. */
    private final Handler handler = new Handler() {
        @Override public long maxBodyBytes(Request head) {
            return switch (head.rawPath()) {
                case "/up", "/no", "/half", "/late", "/whole", "/swallow", "/mirror" -> 64L * MB;
                case "/broken" -> throw new IllegalStateException("a bug");
                default -> 0;
            };
        }

        @Override public void handle(Exchange x) throws Exception {
            called.incrementAndGet();
            Request r = x.request();
            try {
                switch (r.rawPath()) {
                    case "/no" -> x.response().status(401).text("who are you");
                    case "/half" -> x.response().text("read " + r.bodyStream().readNBytes(100_000).length);
                    case "/late" -> {
                        assertTrue(go.await(20, TimeUnit.SECONDS));
                        x.response().text(sum(r.bodyStream()));
                    }
                    case "/whole" -> x.response().text(sum(new java.io.ByteArrayInputStream(r.body())) + " " + r.isStreamed() + " " + (r.body() == r.body()));
                    case "/mirror" -> x.response().stream(out -> r.bodyStream().transferTo(out));
                    case "/swallow" -> {
                        try {
                            r.bodyStream().readAllBytes();
                        } catch (IOException e) {
                            thrown.set(e);
                        }
                        x.response().text("never mind");
                    }
                    default -> x.response().text(sum(r.bodyStream()));
                }
            } catch (Throwable t) {
                thrown.set(t);
                throw t;
            }
        }
    };

    private static String sum(InputStream in) throws IOException {
        CRC32 crc = new CRC32();
        byte[] piece = new byte[10_007];
        long n = 0;
        for (int r; (r = in.read(piece)) >= 0; n += r) crc.update(piece, 0, r);
        return n + " " + crc.getValue();
    }

    private static byte[] bytes(int length) {
        byte[] b = new byte[length];
        new Random(length).nextBytes(b);
        return b;
    }

    private static String sum(byte[] b) throws IOException { return sum(new java.io.ByteArrayInputStream(b)); }

    private HttpServer start(ServerConfig.Builder b) throws IOException {
        return server = HttpServer.start(b.host("127.0.0.1").port(0).maxBodyBytes(100 * KB).shutdownGrace(Duration.ofMillis(500)).build(), handler);
    }

    private static ServerConfig.Builder plain() { return ServerConfig.builder(); }

    private static ServerConfig.Builder tls() { return ServerConfig.builder().tls(certs.serverKeystore("server").build()); }

    private static String post(String path, long length, String... more) {
        return "POST " + path + " HTTP/1.1\r\nHost: t\r\nContent-Length: " + length + "\r\n" + String.join("", more) + "\r\n";
    }

    private static final String CHUNKED = " HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n";

    private static byte[] chunks(byte[] body, int size) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int at = 0; at < body.length; at += size) {
            int n = Math.min(size, body.length - at);
            out.writeBytes((Integer.toHexString(n) + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body, at, n);
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private Raw connect(boolean secure) throws Exception { return secure ? Raw.tls(server.port(), certs.client(null), "localhost") : new Raw(server.port()); }

    private static void eventually(String what, java.util.function.BooleanSupplier check) throws InterruptedException {
        for (int i = 0; i < 200 && !check.getAsBoolean(); i++) Thread.sleep(25);
        assertTrue(check.getAsBoolean(), what);
    }

    private void allGivenBack() throws InterruptedException { eventually("still holds " + server.memory.used(), () -> server.memory.used() == 0); }

    // ---- HTTP/1.1 and TLS

    @Test void largeBodiesArriveWholeAndTheConnectionGoesOn() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            byte[] body = bytes(5 * MB + 17);
            try (Raw c = connect(secure)) {
                assertEquals(sum(body), c.send(post("/up", body.length)).send(body).read().text());
                assertEquals(sum(body), c.send("POST /up" + CHUNKED).send(chunks(body, 70_001)).read().text(), "chunked");
                assertEquals(sum(bytes(100)), c.send(post("/up", 100)).send(bytes(100)).read().text(), "a small one between them");
                assertEquals(sum(body) + " true true", c.send(post("/whole", body.length)).send(body).read().text());
                // the next request in the same packet as the end of the body
                ByteArrayOutputStream both = new ByteArrayOutputStream();
                both.writeBytes(post("/up", 200_000).getBytes(StandardCharsets.US_ASCII));
                both.writeBytes(bytes(200_000));
                both.writeBytes(post("/up", 3).getBytes(StandardCharsets.US_ASCII));
                both.writeBytes(bytes(3));
                c.send(both.toByteArray());
                assertEquals(sum(bytes(200_000)), c.read().text());
                assertEquals(sum(bytes(3)), c.read().text());
            }
            allGivenBack();
            server.close();
        }
    }

    /** The same bytes in any slicing are the same body, with limits, chunk borders and buffer sizes falling anywhere. */
    @Test void slicingDoesNotMatter() throws Exception {
        start(plain());
        Random random = new Random(7);
        try (Raw c = new Raw(server.port())) {
            for (int round = 0; round < 60; round++) {
                byte[] body = bytes(95 * KB + random.nextInt(400 * KB));
                byte[] all = random.nextBoolean() ? BodyBytes.join(post("/up", body.length), body)
                        : BodyBytes.join("POST /up" + CHUNKED, chunks(body, 1 + random.nextInt(90_000)));
                for (int at = 0; at < all.length; ) {
                    int n = Math.min(all.length - at, 1 + random.nextInt(random.nextInt(8) == 0 ? 20 : 60_000));
                    c.send(java.util.Arrays.copyOfRange(all, at, at + n));
                    at += n;
                }
                assertEquals(sum(body), c.read().text(), "round " + round);
            }
        }
        allGivenBack();
    }

    private static final class BodyBytes {
        static byte[] join(String head, byte[] body) {
            byte[] start = head.getBytes(StandardCharsets.US_ASCII);
            byte[] all = java.util.Arrays.copyOf(start, start.length + body.length);
            System.arraycopy(body, 0, all, start.length, body.length);
            return all;
        }
    }

    @Test void whoDoesNotReadStopsTheClientNotTheServer() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            CountDownLatch wait = new CountDownLatch(1);
            server = HttpServer.start((secure ? tls() : plain()).host("127.0.0.1").port(0).maxBodyBytes(100 * KB).build(), new Handler() {
                @Override public long maxBodyBytes(Request head) { return 64L * MB; }

                @Override public void handle(Exchange x) throws Exception {
                    wait.await(20, TimeUnit.SECONDS);
                    x.response().text(sum(x.request().bodyStream()));
                }
            });
            byte[] body = bytes(40 * MB);
            try (Raw c = connect(secure)) {
                CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> {
                    try {
                        c.send(post("/x", body.length)).send(body);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                Thread.sleep(700);
                assertFalse(sending.isDone(), "nobody reads, so it cannot all have been taken");
                assertTrue(server.memory.used() <= RequestAssembler.STREAM_BUFFER + 100 * KB, "holds " + server.memory.used());
                wait.countDown();
                sending.get(30, TimeUnit.SECONDS);
                assertEquals(sum(body), c.read().text());
            }
            allGivenBack();
            server.close();
        }
    }

    @Test void refusingDoesNotWaitForTheBody() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            called.set(0);
            try (Raw c = connect(secure)) {
                Raw.Resp r = c.send(post("/no", 50 * MB)).send(bytes(200 * KB)).read();
                assertEquals(401, r.status());
                assertEquals("close", r.header("connection"), "what follows is body, not a request");
                // a request hidden behind the part that was sent must not be served
                try {
                    c.send(Raw.get("/up")).send(Raw.get("/up"));
                } catch (IOException closed) {
                    // even better
                }
                assertTrue(c.drainsToClose());
            }
            assertEquals(1, called.get());
            allGivenBack();
            server.close();
        }
    }

    /** The body was complete a moment before the answer, or a moment after: the request behind it is either served or never seen, but the answer to the first is whole. */
    @Test void aRequestBehindAnUnreadBodyIsNotMistaken() throws Exception {
        start(plain());
        for (int round = 0; round < 40; round++) {
            called.set(0);
            try (Raw c = new Raw(server.port())) {
                c.send(BodyBytes.join(post("/half", 150 * KB), bytes(150 * KB)));
                try {
                    c.send(post("/up", 3)).send(bytes(3));
                } catch (IOException closed) {
                    // the answer has to be there all the same
                }
                Raw.Resp first = c.read();
                assertEquals("read 100000", first.text());
                if (first.header("connection") == null) assertEquals(sum(bytes(3)), c.read().text());
                else assertTrue(c.drainsToClose());
            }
        }
    }

    @Test void theClientIsAskedForTheBodyWhenSomebodyWantsIt() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            try (Raw c = connect(secure)) {
                assertEquals(401, c.send(post("/no", 9 * MB, "Expect: 100-continue\r\n")).read().status(), "no 100 before it");
                assertTrue(c.serverCloses());
            }
            byte[] body = bytes(300 * KB);
            try (Raw c = connect(secure)) {
                assertEquals(100, c.send(post("/up", body.length, "Expect: 100-continue\r\n")).read().status());
                assertEquals(sum(body), c.send(body).read().text());
                assertEquals(sum(bytes(3)), c.send(post("/up", 3)).send(bytes(3)).read().text());
            }
            server.close();
        }
    }

    @Test void tooLargeAndMalformed() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            called.set(0);
            for (String path : new String[] {"/x", "/broken"}) {
                try (Raw c = connect(secure)) {
                    assertEquals(413, c.send(post(path, 100 * KB + 1)).read().status(), "a route that does not ask for more");
                }
                try (Raw c = connect(secure)) {
                    assertEquals(413, c.send("POST " + path + CHUNKED).send(chunks(bytes(101 * KB), 5000)).read().status());
                }
            }
            try (Raw c = connect(secure)) {
                assertEquals(413, c.send(post("/up", 64L * MB + 1)).read().status(), "more than the route takes");
            }
            try (Raw c = connect(secure)) {
                assertEquals(400, c.send(post("/up", 1, "Transfer-Encoding: chunked\r\n")).read().status(), "both framings");
            }
            assertEquals(0, called.get(), "none of them is worth calling anybody");

            try (Raw c = connect(secure)) {
                assertEquals(400, c.send("POST /up" + CHUNKED).send("30d40\r\n").send(bytes(200_000)).send("\r\nZZ\r\n").read().status());
                assertTrue(c.drainsToClose());
            }
            assertEquals(400, assertInstanceOf(BodyException.class, thrown.get()).status());
            // caught by the handler: its answer counts, and nothing after it does
            try (Raw c = connect(secure)) {
                Raw.Resp r = c.send("POST /swallow" + CHUNKED).send("30d40\r\n").send(bytes(200_000)).send("\r\n0\r\nTrailer: x\r\n\r\n").read();
                assertEquals("never mind", r.text());
                assertEquals("close", r.header("connection"));
            }
            allGivenBack();
            server.close();
        }
    }

    @Test void aChunkedBodyHasTheLimitOfItsRoute() throws Exception {
        server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).maxBodyBytes(100 * KB).build(), new Handler() {
            @Override public long maxBodyBytes(Request head) { return MB; }
            @Override public void handle(Exchange x) throws Exception { x.response().text(sum(x.request().bodyStream())); }
        });
        try (Raw c = new Raw(server.port())) {
            assertEquals(sum(bytes(MB)), c.send("POST /" + CHUNKED).send(chunks(bytes(MB), 9999)).read().text(), "exactly the limit");
            assertEquals(413, c.send("POST /" + CHUNKED).send(chunks(bytes(MB + 1), 9999)).read().status());
        }
        allGivenBack();
    }

    @Test void aClientThatDripsIsGivenUpOnAndASlowHandlerIsNot() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start((secure ? tls() : plain()).bodyTimeout(Duration.ofMillis(600)));
            try (Raw c = connect(secure)) {
                c.send(post("/up", MB)).send(bytes(1000));
                long start = System.nanoTime();
                CompletableFuture<Void> drip = CompletableFuture.runAsync(() -> {
                    try {
                        for (int i = 0; i < 100; i++) {
                            c.send("x");
                            Thread.sleep(100);
                        }
                    } catch (IOException | InterruptedException gaveUp) {
                        // as it should
                    }
                });
                if (secure) assertTrue(c.drainsToClose());
                else assertEquals(408, c.read().status());
                assertTrue(System.nanoTime() - start < 5_000_000_000L);
                drip.get(20, TimeUnit.SECONDS);
            }
            eventually("the handler was told", () -> thrown.get() instanceof BodyException);
            assertEquals(1, server.timeouts());
            byte[] body = bytes(3 * MB);
            try (Raw c = connect(secure)) {
                CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> {
                    try {
                        c.send(post("/late", body.length)).send(body);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                Thread.sleep(1500);
                go.countDown();
                assertEquals(sum(body), c.read().text(), "the handler took its time, not the client");
                sending.get(10, TimeUnit.SECONDS);
            }
            allGivenBack();
            server.close();
        }
    }

    @Test void aClientThatLeavesEndsTheReading() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            thrown.set(null);
            try (Raw c = connect(secure)) {
                c.send(post("/up", 10 * MB)).send(bytes(MB));
            }
            eventually("the handler was told", () -> thrown.get() != null);
            assertInstanceOf(BodyException.class, thrown.get());
            allGivenBack();
            eventually("closed", () -> server.activeConnections() == 0);
            server.close();
        }
    }

    @Test void stoppingTheServerEndsTheReading() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            thrown.set(null);
            called.set(0);
            try (Raw c = connect(secure)) {
                c.send(post("/up", 10 * MB)).send(bytes(MB));
                eventually("running", () -> called.get() == 1);
                long start = System.nanoTime();
                server.close();
                assertTrue(System.nanoTime() - start < 4_000_000_000L);
            }
            eventually("the handler was told", () -> thrown.get() != null);
        }
    }

    /** The answer is written while the body is still read. */
    @Test void bothWaysAtOnce() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            start(secure ? tls() : plain());
            byte[] body = bytes(6 * MB);
            try (Raw c = connect(secure)) {
                CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> {
                    try {
                        c.send(post("/mirror", body.length)).send(body);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                assertEquals(sum(body), sum(c.read().body()));
                sending.get(10, TimeUnit.SECONDS);
            }
            allGivenBack();
            server.close();
        }
    }

    @Test void bodiesTogetherStayWithinMaxBufferedBytes() throws Exception {
        start(plain().maxBufferedBytes(MB).maxMessageBytes(64 * KB));
        List<Raw> clients = new ArrayList<>();
        try {
            int refused = 0;
            for (int i = 0; i < 12; i++) {
                Raw c = new Raw(server.port());
                clients.add(c);
                CompletableFuture.runAsync(() -> {
                    try {
                        c.send(post("/late", 10 * MB)).send(bytes(600 * KB));
                    } catch (IOException e) {
                        // refused
                    }
                });
                Thread.sleep(60);
                assertTrue(server.memory.used() <= MB, "holds " + server.memory.used());
            }
            go.countDown();
            for (Raw c : clients) {
                c.socket.setSoTimeout(700);
                try {
                    if (c.read().status() == 503) refused++;
                } catch (java.net.SocketTimeoutException stillUploading) {
                    // it fitted
                }
            }
            assertTrue(refused > 0 && refused < 12, refused + " refused");
        } finally {
            for (Raw c : clients) c.close();
        }
        allGivenBack();
    }

    /** With handlers on the selector thread nobody would read what the handler waits for. */
    @Test void onTheSelectorThreadItFailsInsteadOfHanging() throws Exception {
        start(plain().executor(Runnable::run));
        try (Raw c = new Raw(server.port())) {
            assertEquals(500, c.send(post("/up", MB)).send(bytes(1000)).read().status());
        }
        try (Raw c = new Raw(server.port())) {
            assertEquals(200, c.send(post("/up", 5)).send(bytes(5)).read().status());
        }
    }

    // ---- HTTP/2

    private static final class H2 implements AutoCloseable {
        final Socket socket;
        final H2FrameReader reader;
        final HpackDecoder decoder = new HpackDecoder(4096, 1 << 16, 100);
        final Map<Integer, Long> window = new HashMap<>(Map.of(0, 65_535L));

        H2(HttpServer s) throws IOException {
            socket = new Socket("127.0.0.1", s.port());
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(H2Connection.PREFACE);
            send(H2FrameWriter.settings());
            reader = new H2FrameReader(socket.getInputStream(), 1 << 16);
        }

        void send(ByteBuffer frames) throws IOException {
            socket.getOutputStream().write(frames.array(), frames.position(), frames.remaining());
            socket.getOutputStream().flush();
        }

        void post(int id, String path, String... more) throws IOException {
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            String[] pseudo = {":method", "POST", ":scheme", "http", ":path", path, ":authority", "t"};
            for (int i = 0; i < pseudo.length; i += 2) HpackEncoder.field(block, pseudo[i], pseudo[i + 1]);
            for (int i = 0; i < more.length; i += 2) HpackEncoder.field(block, more[i], more[i + 1]);
            window.put(id, 65_535L);
            send(H2FrameWriter.headers(id, block.toByteArray(), false, 16_384));
        }

        /** Sends as the windows allow, reading what makes them larger. */
        void body(int id, byte[] body, boolean end) throws Exception {
            for (int at = 0; at < body.length; ) {
                int n = (int) Math.min(Math.min(16_384, body.length - at), Math.min(window.get(0), window.get(id)));
                if (n <= 0) {
                    H2Frame f = reader.next();
                    assertNotNull(f);
                    if (!(f instanceof H2Frame.WindowUpdate) && !(f instanceof H2Frame.Settings)) throw new AssertionError("while sending: " + f);
                    note(f);
                    continue;
                }
                window.merge(0, (long) -n, Long::sum);
                window.merge(id, (long) -n, Long::sum);
                send(H2FrameWriter.data(id, body, at, n, end && at + n == body.length));
                at += n;
            }
        }

        private void note(H2Frame f) {
            if (f instanceof H2Frame.WindowUpdate w) window.merge(w.streamId(), (long) w.increment(), Long::sum);
        }

        H2Frame next() throws Exception {
            while (true) {
                H2Frame f = reader.next();
                note(f);
                if (!(f instanceof H2Frame.Settings) && !(f instanceof H2Frame.WindowUpdate)) return f;
            }
        }

        String status(H2Frame f) throws HpackException {
            Map<String, String> out = new HashMap<>();
            byte[] block = ((H2Frame.HeaderBlock) f).block();
            decoder.decode(block, 0, block.length, out::put);
            return out.get(":status");
        }

        String text() throws Exception { return new String(((H2Frame.Data) next()).data(), StandardCharsets.UTF_8); }

        @Override public void close() throws IOException { socket.close(); }
    }

    @Test void overHttp2() throws Exception {
        start(tls());
        byte[] body = bytes(7 * MB + 3);
        try (HttpClient c = HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_2).build()) {
            List<CompletableFuture<HttpResponse<String>>> all = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                HttpRequest.BodyPublisher known = HttpRequest.BodyPublishers.ofByteArray(body);
                HttpRequest request = HttpRequest.newBuilder(URI.create("https://localhost:" + server.port() + "/up")).timeout(Duration.ofSeconds(40))
                        .POST(i % 2 == 0 ? known : HttpRequest.BodyPublishers.fromPublisher(known)).build();      // without a content-length
                all.add(c.sendAsync(request, HttpResponse.BodyHandlers.ofString()));
            }
            for (var one : all) {
                assertEquals(HttpClient.Version.HTTP_2, one.get(40, TimeUnit.SECONDS).version());
                assertEquals(sum(body), one.get().body());
            }
        }
        allGivenBack();
    }

    @Test void overHttp2TheWindowIsTheLimit() throws Exception {
        start(plain());
        byte[] body = bytes(3 * MB);
        try (H2 c = new H2(server)) {
            c.post(1, "/late", "content-length", "" + body.length);
            eventually("running", () -> called.get() == 1);
            CompletableFuture<Void> sending = CompletableFuture.runAsync(() -> {
                try {
                    c.body(1, body, true);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            Thread.sleep(500);
            assertFalse(sending.isDone());
            assertTrue(server.memory.used() <= MB, "holds " + server.memory.used());
            go.countDown();
            sending.get(10, TimeUnit.SECONDS);
            assertEquals("200", c.status(c.next()));
            assertEquals(sum(body), c.text());
        }
        allGivenBack();
    }

    @Test void overHttp2AClientThatIgnoresTheWindowLosesItsStream() throws Exception {
        start(plain());
        try (H2 c = new H2(server)) {
            c.post(1, "/late", "content-length", "" + 10 * MB);
            byte[] piece = new byte[16_384];
            for (int i = 0; i < 70; i++) c.send(H2FrameWriter.data(1, piece, 0, piece.length, false));
            assertEquals(H2Error.FLOW_CONTROL_ERROR, assertInstanceOf(H2Frame.Reset.class, c.next()).code());
            assertTrue(server.memory.used() <= MB + 100 * KB);
            c.post(3, "/up");
            c.body(3, bytes(10), true);
            assertEquals("200", c.status(c.next()), "the connection goes on");
        }
        allGivenBack();                    // although the handler of the first still knows nothing of it
    }

    @Test void overHttp2RefusingDoesNotWaitForTheBody() throws Exception {
        start(plain());
        try (H2 c = new H2(server)) {
            for (int id = 1; id < 400; id += 2) {
                c.post(id, "/no", "content-length", "" + 9 * MB);
                c.send(H2FrameWriter.data(id, new byte[100], 0, 100, false));
                assertEquals("401", c.status(c.next()));
                assertEquals("who are you", c.text());
                assertEquals(H2Error.NO_ERROR, assertInstanceOf(H2Frame.Reset.class, c.next()).code());
                c.send(H2FrameWriter.data(id, new byte[100], 0, 100, false));        // was on its way
            }
            c.post(401, "/no", "content-length", "" + 9 * MB, "expect", "100-continue");
            assertEquals("401", c.status(c.next()));
            c.next();
            c.next();
            c.post(403, "/up", "content-length", "" + 200 * KB, "expect", "100-continue");
            assertEquals("100", c.status(c.next()));
            c.body(403, bytes(200 * KB), true);
            assertEquals("200", c.status(c.next()));
            assertEquals(sum(bytes(200 * KB)), c.text());
        }
        allGivenBack();
    }

    @Test void overHttp2WhatGoesWrong() throws Exception {
        start(plain().bodyTimeout(Duration.ofMillis(600)));
        try (H2 c = new H2(server)) {
            c.post(1, "/up", "content-length", "" + 65 * MB);
            assertEquals("413", c.status(c.next()));
            assertInstanceOf(H2Frame.Reset.class, c.next());
            assertEquals(0, called.get());

            c.post(3, "/up", "content-length", "" + 200 * KB);
            eventually("started", () -> called.get() == 1);                           // one that is over before that is never handled
            c.body(3, bytes(150 * KB), true);                                         // shorter than it said
            assertEquals(H2Error.PROTOCOL_ERROR, assertInstanceOf(H2Frame.Reset.class, c.next()).code());
            eventually("told", () -> thrown.get() instanceof BodyException);
            thrown.set(null);

            c.post(5, "/up", "content-length", "" + 200 * KB);
            c.body(5, bytes(1000), false);
            eventually("started", () -> called.get() == 2);
            c.send(H2FrameWriter.reset(5, H2Error.CANCEL));
            eventually("told", () -> thrown.get() instanceof BodyException);
            thrown.set(null);

            c.post(7, "/up", "content-length", "" + 200 * KB);                        // and then nothing
            assertEquals("408", c.status(c.next()));
            assertInstanceOf(H2Frame.Reset.class, c.next());

            c.post(9, "/up", "content-length", "" + 200 * KB);
            c.body(9, bytes(1000), false);
        }
        eventually("told that the connection is gone", () -> server.activeConnections() == 0);
        allGivenBack();
    }
}
