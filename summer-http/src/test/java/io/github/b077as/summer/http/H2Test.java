package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2Test {
    @TempDir static Path dir;
    private static TestCerts certs;
    private static Path file;
    private static final byte[] BIG = new byte[1_000_000];
    private final List<HttpServer> servers = new ArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch running = new CountDownLatch(4);

    @BeforeAll static void setUp() throws Exception {
        certs = TestCerts.create(dir);
        for (int i = 0; i < BIG.length; i++) BIG[i] = (byte) (i * 31);
        file = Files.write(dir.resolve("big.bin"), BIG);
    }

    @AfterEach void stop() {
        release.countDown();
        servers.forEach(HttpServer::close);
    }

    private final Handler handler = x -> {
        Request r = x.request();
        Response res = x.response();
        switch (r.rawPath()) {
            case "/big" -> res.body(BIG);
            case "/stream" -> res.stream(out -> {
                for (int i = 0; i < 100; i++) out.write(BIG, i * 10_000, 10_000);
            });
            case "/file" -> res.file(file);
            case "/gone" -> {
                Path f = Files.writeString(Files.createTempFile(dir, "gone", null), "hello");
                res.file(f);
                Files.writeString(f, "longer than before");
            }
            case "/empty" -> res.status(204);
            case "/slow" -> {
                running.countDown();
                release.await(10, TimeUnit.SECONDS);
                res.text("slow");
            }
            case "/echo" -> res.body(r.body());
            default -> res.header("x-cookie", String.valueOf(r.headers().first("cookie")))
                    .text(r.protocol() + " " + r.method() + " " + r.target() + " " + r.headers().first("host"));
        }
    };

    private HttpServer start(ServerConfig.Builder b) throws IOException {
        HttpServer s = HttpServer.start(b.port(0).host("127.0.0.1").shutdownGrace(Duration.ofSeconds(3)).build(), handler);
        servers.add(s);
        return s;
    }

    // ---- with the JDK's client, over TLS

    private HttpClient client() throws Exception {
        return HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_2).build();
    }

    private static HttpRequest.Builder to(HttpServer s, String path) {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + path)).timeout(Duration.ofSeconds(20));
    }

    private ServerConfig.Builder tls() {
        return ServerConfig.builder().tls(certs.serverKeystore("server").build());
    }

    @Test void theJdkClientGetsEveryKindOfResponse() throws Exception {
        HttpServer s = start(tls());
        HttpClient c = client();
        HttpResponse<String> first = c.send(to(s, "/a?q=1").header("cookie", "a=1").header("cookie", "b=2").build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_2, first.version());
        assertEquals("HTTP/2 GET /a?q=1 localhost:" + s.port(), first.body());
        assertTrue(first.headers().firstValue("x-cookie").orElseThrow().contains("a=1"));
        assertTrue(first.headers().firstValue("date").isPresent());
        for (String path : new String[] {"/big", "/stream", "/file"}) {
            HttpResponse<byte[]> r = c.send(to(s, path).build(), HttpResponse.BodyHandlers.ofByteArray());
            assertArrayEquals(BIG, r.body(), path);
        }
        assertEquals(500, c.send(to(s, "/gone").build(), HttpResponse.BodyHandlers.ofString()).statusCode(), "as over HTTP/1.1");
        byte[] upload = java.util.Arrays.copyOf(BIG, 500_000);
        assertArrayEquals(upload, c.send(to(s, "/echo").POST(HttpRequest.BodyPublishers.ofByteArray(upload)).build(),
                HttpResponse.BodyHandlers.ofByteArray()).body());
        assertEquals(413, c.send(to(s, "/echo").POST(HttpRequest.BodyPublishers.ofByteArray(new byte[2 << 20])).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode());
        assertEquals(204, c.send(to(s, "/empty").build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        HttpResponse<String> head = c.send(to(s, "/big").method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("1000000", head.headers().firstValue("content-length").orElseThrow());
        assertEquals("", head.body());
    }

    @Test void manyStreamsShareOneConnection() throws Exception {
        HttpServer s = start(tls());
        HttpClient c = client();
        c.send(to(s, "/warm").build(), HttpResponse.BodyHandlers.discarding());
        List<CompletableFuture<HttpResponse<byte[]>>> all = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            all.add(c.sendAsync(to(s, "/echo").POST(HttpRequest.BodyPublishers.ofByteArray(java.util.Arrays.copyOf(BIG, 1000 + i * 500))).build(),
                    HttpResponse.BodyHandlers.ofByteArray()));
        }
        for (int i = 0; i < 60; i++) assertEquals(1000 + i * 500, all.get(i).get(30, TimeUnit.SECONDS).body().length);
        assertEquals(1, s.tlsHandshakes());
    }

    // ---- frame by frame, as h2c

    /** A client that does exactly what it is told. */
    private static final class Client implements AutoCloseable {
        final Socket socket;
        final OutputStream out;
        final H2FrameReader reader;
        final HpackDecoder decoder = new HpackDecoder(4096, 1 << 16, 100);

        Client(HttpServer s, int... settings) throws IOException { this(new Socket("127.0.0.1", s.port()), settings); }

        Client(Socket connected, int... settings) throws IOException {
            socket = connected;
            socket.setSoTimeout(10_000);
            out = socket.getOutputStream();
            out.write(H2Connection.PREFACE);
            send(H2FrameWriter.settings(settings));
            InputStream in = socket.getInputStream();
            reader = new H2FrameReader(in, 1 << 16);
        }

        void send(ByteBuffer frames) throws IOException {
            out.write(frames.array(), frames.position(), frames.remaining());
            out.flush();
        }

        static byte[] block(String... namesAndValues) {
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            for (int i = 0; i < namesAndValues.length; i += 2) HpackEncoder.field(block, namesAndValues[i], namesAndValues[i + 1]);
            return block.toByteArray();
        }

        static byte[] get(String path, String... more) {
            byte[] start = block(":method", "GET", ":scheme", "http", ":path", path, ":authority", "t");
            byte[] rest = block(more);
            byte[] all = java.util.Arrays.copyOf(start, start.length + rest.length);
            System.arraycopy(rest, 0, all, start.length, rest.length);
            return all;
        }

        void request(int id, byte[] block, boolean end) throws IOException {
            send(H2FrameWriter.headers(id, block, end, 16_384));
        }

        /** The next frame that is not connection housekeeping; null when the server closed. */
        H2Frame next() throws Exception {
            while (true) {
                H2Frame f = reader.next();
                if (f instanceof H2Frame.Settings || f instanceof H2Frame.WindowUpdate) continue;
                return f;
            }
        }

        Map<String, String> headers(H2Frame frame) throws HpackException {
            var block = (H2Frame.HeaderBlock) frame;
            Map<String, String> out = new HashMap<>();
            decoder.decode(block.block(), 0, block.block().length, out::put);
            return out;
        }

        int goAway() throws Exception {
            for (H2Frame f = next(); f != null; f = next()) if (f instanceof H2Frame.GoAway g) return g.code();
            return -1;
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    @Test void h2cByPriorKnowledge() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s)) {
            c.request(1, Client.get("/x"), true);
            assertEquals("200", c.headers(c.next()).get(":status"));
            assertEquals("HTTP/2 GET /x t", new String(((H2Frame.Data) c.next()).data(), StandardCharsets.UTF_8));
            c.send(H2FrameWriter.pingAck(new byte[8]));
        }
        assertEquals(1, s.requestsServed());
    }

    @Test void thePrefaceMayArriveByteByByteAndMethodsStartingWithPStillWork() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Socket socket = new Socket("127.0.0.1", s.port())) {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(10_000);
            for (byte b : H2Connection.PREFACE) {
                socket.getOutputStream().write(b);
                socket.getOutputStream().flush();
                Thread.sleep(2);
            }
            socket.getOutputStream().write(H2FrameWriter.settings().array());
            assertTrue(new H2FrameReader(socket.getInputStream(), 1024).next() instanceof H2Frame.Settings);
        }
        for (String method : new String[] {"POST", "PUT", "PATCH"}) {
            try (Raw c = new Raw(s.port())) {
                c.send(method.substring(0, 1));
                Thread.sleep(20);
                assertEquals(200, c.send(method.substring(1) + " /p HTTP/1.1\r\nHost: t\r\nContent-Length: 0\r\n\r\n").read().status(), method);
            }
        }
    }

    @Test void whatHttp11RefusesIsRefusedHereToo() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        String[][] malformed = {
                {"connection", "close"}, {"transfer-encoding", "chunked"}, {"te", "gzip"}, {"upgrade", "x"},
                {"X-Upper", "1"}, {"bad name", "1"}, {"x", "a\r\nb: c"}, {"x", " padded"}, {"host", "other"},
                {":status", "200"}, {":path", "/twice"}, {"content-length", "5"}, {"content-length", "-1"},
        };
        try (Client c = new Client(s)) {
            int id = 1;
            for (String[] field : malformed) {
                c.request(id, Client.get("/x", field), true);
                assertEquals(new H2Frame.Reset(id, H2Error.PROTOCOL_ERROR), c.next(), field[0] + ": " + field[1]);
                id += 2;
            }
            for (String path : new String[] {"", "x", "/a b", "/a#b", "/\\.env", "*"}) {
                c.request(id, Client.block(":method", "GET", ":scheme", "http", ":path", path, ":authority", "t"), true);
                assertEquals(new H2Frame.Reset(id, H2Error.PROTOCOL_ERROR), c.next(), "path " + path);
                id += 2;
            }
            c.request(id, Client.block(":method", "TRACE", ":scheme", "http", ":path", "/", ":authority", "t"), true);
            assertEquals("501", c.headers(c.next()).get(":status"));
            c.request(id + 2, Client.get("/fine"), true);
            assertEquals("200", c.headers(c.next()).get(":status"), "the connection survives all of that");
        }
    }

    @Test void rapidResetEndsTheConnection() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s)) {
            for (int id = 1; id < 1_000; id += 2) {
                c.request(id, Client.get("/slow"), true);
                c.send(H2FrameWriter.reset(id, H2Error.CANCEL));
            }
            assertEquals(H2Error.ENHANCE_YOUR_CALM, c.goAway());
        }
        assertTrue(s.requestsServed() <= 101, "served " + s.requestsServed());
    }

    @Test void madeYouResetEndsTheConnection() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s)) {
            for (int id = 1; id < 1_000; id += 2) {
                c.request(id, Client.get("/slow"), true);
                c.send(ByteBuffer.wrap(new byte[] {0, 0, 4, 8, 0, 0, 0, (byte) (id >> 8), (byte) id, 0, 0, 0, 0}));  // increment 0
            }
            assertEquals(H2Error.ENHANCE_YOUR_CALM, c.goAway());
        }
        assertTrue(s.requestsServed() <= 101, "served " + s.requestsServed());
    }

    @Test void resetStreamsKeepCountingWhileTheirHandlersRun() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxConcurrentStreams(4));
        try (Client c = new Client(s)) {
            for (int id = 1; id <= 7; id += 2) c.request(id, Client.get("/slow"), true);
            assertTrue(running.await(5, TimeUnit.SECONDS));
            for (int id = 1; id <= 7; id += 2) c.send(H2FrameWriter.reset(id, H2Error.CANCEL));
            c.request(9, Client.get("/x"), true);
            assertEquals(new H2Frame.Reset(9, H2Error.REFUSED_STREAM), c.next());
        }
    }

    @Test void floodsEndTheConnection() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s)) {
            byte[] ping = new byte[8];
            ByteBuffer one = ByteBuffer.wrap(new byte[] {0, 0, 8, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
            for (int i = 0; i < 200; i++) c.send(one.duplicate());
            assertEquals(H2Error.ENHANCE_YOUR_CALM, c.goAway(), "ping flood " + ping.length);
        }
        try (Client c = new Client(s)) {
            c.send(ByteBuffer.wrap(new byte[] {0, 0, 0, 1, 0, 0, 0, 0, 1}));                    // HEADERS, not ended
            for (int i = 0; i < 100; i++) c.send(ByteBuffer.wrap(new byte[] {0, 0, 0, 9, 0, 0, 0, 0, 1}));
            assertEquals(H2Error.ENHANCE_YOUR_CALM, c.goAway(), "CONTINUATION flood");
        }
        try (Client c = new Client(s)) {
            byte[] big = Client.get("/x", "x-big", "~".repeat(20_000));
            c.request(1, big, true);
            assertEquals(H2Error.ENHANCE_YOUR_CALM, c.goAway(), "header block over the limit");
        }
    }

    @Test void aClientThatGrantsNoWindowLosesTheStream() throws Exception {
        HttpServer s = start(ServerConfig.builder().writeTimeout(Duration.ofMillis(500)));
        try (Client c = new Client(s, 4, 0)) {
            c.request(1, Client.get("/big"), true);
            assertEquals("200", c.headers(c.next()).get(":status"));
            assertEquals(new H2Frame.Reset(1, H2Error.CANCEL), c.next());
        }
    }

    /** A byte of window just before each timeout kept a response, and its thread, for as long as the client liked. */
    @Test void aClientThatGrantsAByteNowAndThenLosesTheStream() throws Exception {
        HttpServer s = start(ServerConfig.builder().writeTimeout(Duration.ofMillis(500)));
        try (Client c = new Client(s, 4, 0)) {
            c.request(1, Client.get("/big"), true);
            var granting = Thread.startVirtualThread(() -> {
                try {
                    for (int i = 0; i < 100; i++) {
                        Thread.sleep(100);
                        c.send(H2FrameWriter.windowUpdate(1, 1));
                    }
                } catch (IOException | InterruptedException over) {
                    // the test has ended
                }
            });
            long started = System.nanoTime();
            H2Frame f = c.next();
            while (!(f instanceof H2Frame.Reset)) f = c.next();
            assertEquals(new H2Frame.Reset(1, H2Error.CANCEL), f);
            assertTrue(System.nanoTime() - started < 3_000_000_000L);
            granting.interrupt();
        }
    }

    /** Asks and asks with all the window there is, and reads nothing: once every answer was kept in memory. */
    @Test void aClientThatDoesNotReadCannotAskForEver() throws Exception {
        var handled = new java.util.concurrent.atomic.AtomicInteger();
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").writeTimeout(Duration.ofSeconds(4))
                .shutdownGrace(Duration.ofMillis(200)).build(), x -> {
            handled.incrementAndGet();
            x.response().body(new byte[16_000]);
        });
        servers.add(s);
        try (Client c = new Client(s, 4, Integer.MAX_VALUE)) {
            c.send(H2FrameWriter.windowUpdate(0, Integer.MAX_VALUE - 65_535));
            var asking = Thread.startVirtualThread(() -> {
                try {
                    for (int id = 1; id < 40_000; id += 2) c.request(id, Client.get("/"), true);
                } catch (IOException stopped) {
                    // it stops taking them, and then it closes
                }
            });
            Thread.sleep(2_000);
            // what the sockets' own buffers took, and then as many as may be open, twice
            assertTrue(handled.get() < 2_000, handled + " answers");
            for (int i = 0; i < 100 && s.activeConnections() > 0; i++) Thread.sleep(100);
            assertEquals(0, s.activeConnections(), "and the write timeout ends it");
            asking.join(2_000);
        }
    }

    /** Many streams wait for the connection's window, which opens a little at a time: all of them get there. */
    @Test void everyStreamGetsItsShareOfASmallWindow() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s, 4, 1_000_000)) {
            for (int id = 1; id < 40; id += 2) c.request(id, Client.get("/big"), true);
            long left = 20 * 1_000_000L;
            int ended = 0;
            while (left > 0) {
                if (c.next() instanceof H2Frame.Data d) {
                    left -= d.data().length;
                    if (d.endStream()) ended++;
                    c.send(H2FrameWriter.windowUpdate(0, Math.max(1, d.data().length)));
                }
            }
            assertEquals(20, ended);
        }
    }

    @Test void aRequestThatStopsHalfWayIsCancelled() throws Exception {
        HttpServer s = start(ServerConfig.builder().bodyTimeout(Duration.ofMillis(500)));
        try (Client c = new Client(s)) {
            c.request(1, Client.block(":method", "POST", ":scheme", "http", ":path", "/echo", ":authority", "t"), false);
            assertEquals(new H2Frame.Reset(1, H2Error.CANCEL), c.next());
        }
    }

    @Test void idleConnectionsAreClosedPolitely() throws Exception {
        HttpServer s = start(ServerConfig.builder().idleTimeout(Duration.ofMillis(500)));
        try (Client c = new Client(s)) {
            assertEquals(H2Error.NO_ERROR, c.goAway());
        }
    }

    @Test void shutdownLetsRunningStreamsFinish() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Client c = new Client(s)) {
            c.request(1, Client.get("/slow"), true);
            Thread.sleep(200);
            Thread closer = Thread.ofPlatform().start(s::close);
            assertTrue(c.next() instanceof H2Frame.GoAway);
            release.countDown();
            assertEquals("200", c.headers(c.next()).get(":status"));
            assertEquals("slow", new String(((H2Frame.Data) c.next()).data(), StandardCharsets.UTF_8));
            closer.join(5_000);
        }
        assertEquals(0, s.activeConnections());
    }

    /** The end of a response that takes longer than the idle timeout: nothing was open any more, but it was still being written. */
    @Test void aSlowReaderGetsTheLastBytesToo() throws Exception {
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").idleTimeout(Duration.ofMillis(500))
                .shutdownGrace(Duration.ofMillis(200)).build(), x -> x.response().body(new byte[Integer.parseInt(x.request().rawPath().substring(1))]));
        servers.add(s);
        List<CompletableFuture<Integer>> all = new ArrayList<>();
        // for some of these sizes it is the last write that waits for the client
        for (int i = 1; i <= 120; i++) {
            int size = i * 4_000;
            var got = new CompletableFuture<Integer>();
            all.add(got);
            Thread.startVirtualThread(() -> {
                Socket socket = new Socket();
                int n = 0;
                try {
                    socket.setReceiveBufferSize(16_384);
                    socket.connect(new java.net.InetSocketAddress("127.0.0.1", s.port()));
                    try (Client c = new Client(socket, 4, Integer.MAX_VALUE)) {
                        c.send(H2FrameWriter.windowUpdate(0, 1 << 28));
                        c.request(1, Client.get("/" + size), true);
                        Thread.sleep(3_000);
                        while (c.next() instanceof H2Frame f) {
                            if (f instanceof H2Frame.Data d) n += d.data().length;
                            if (f instanceof H2Frame.Data d && d.endStream()) break;
                        }
                    }
                } catch (Exception cutOff) {
                    // n tells
                }
                got.complete(n);
            });
        }
        for (int i = 1; i <= 120; i++) assertEquals(i * 4_000, all.get(i - 1).get(20, TimeUnit.SECONDS));
    }

    private Client withHandler(Handler h) throws IOException {
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").shutdownGrace(Duration.ofSeconds(3)).build(), h);
        servers.add(s);
        return new Client(s);
    }

    @Test void anErrorInAWriterEndsTheStream() throws Exception {
        try (Client c = withHandler(x -> x.response().stream(out -> { throw new StackOverflowError(); }))) {
            c.request(1, Client.get("/"), true);
            assertEquals("200", c.headers(c.next()).get(":status"));
            assertEquals(new H2Frame.Reset(1, H2Error.INTERNAL_ERROR), c.next());
        }
    }

    /** An application that keeps the stream for later: DATA after the end would cost the client the whole connection. */
    @Test void nothingIsWrittenAfterTheEnd() throws Exception {
        var kept = new CompletableFuture<EventStream>();
        try (Client c = withHandler(x -> {
            if (x.request().rawPath().equals("/events")) x.response().events(kept::complete);
            else x.response().text("ok");
        })) {
            c.request(1, Client.get("/events"), true);
            assertEquals("200", c.headers(c.next()).get(":status"));
            assertTrue(((H2Frame.Data) c.next()).endStream());
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> kept.get().send("late"));
            c.request(3, Client.get("/"), true);
            assertEquals(3, ((H2Frame.HeaderBlock) c.next()).streamId());
        }
    }

    @Test void nothingIsSentOnAStreamTheClientReset() throws Exception {
        try (Client c = withHandler(handler)) {
            c.request(1, Client.get("/slow"), true);
            while (running.getCount() == 4) Thread.sleep(10);
            c.send(H2FrameWriter.reset(1, H2Error.CANCEL));
            c.request(3, Client.get("/x"), true);
            assertEquals(3, ((H2Frame.HeaderBlock) c.next()).streamId());
            assertEquals(3, ((H2Frame.Data) c.next()).streamId());
            release.countDown();
            Thread.sleep(300);
            c.request(5, Client.get("/x"), true);
            assertEquals(5, ((H2Frame.HeaderBlock) c.next()).streamId());
        }
    }

    /** The JDK closes the socket when an interrupted thread writes to it, and with it every other stream. */
    @Test void anInterruptedStreamDoesNotEndTheOthers() throws Exception {
        try (Client c = withHandler(x -> {
            if (!x.request().rawPath().equals("/events")) {
                handler.handle(x);
                return;
            }
            x.response().events(events -> {
                try {
                    running.countDown();
                    Thread.sleep(60_000);
                } catch (InterruptedException stopping) {
                    Thread.currentThread().interrupt();
                }
                events.send("bye");
            });
        })) {
            c.request(1, Client.get("/slow"), true);
            c.request(3, Client.get("/events"), true);
            while (running.getCount() > 2) Thread.sleep(10);
            Thread closer = Thread.ofPlatform().start(servers.getLast()::close);
            StringBuilder events = new StringBuilder();
            for (boolean ended = false; !ended; ) {
                H2Frame f = c.next();
                org.junit.jupiter.api.Assertions.assertNotNull(f, "the connection was closed");
                if (f instanceof H2Frame.Data d) {
                    events.append(new String(d.data(), StandardCharsets.UTF_8));
                    ended = d.endStream();
                }
            }
            assertEquals("data: bye\n\n", events.toString());
            release.countDown();
            H2Frame f = c.next();
            if (f instanceof H2Frame.GoAway) f = c.next();
            assertEquals("200", c.headers(f).get(":status"));
            f = c.next();
            if (f instanceof H2Frame.GoAway) f = c.next();
            assertEquals("slow", new String(((H2Frame.Data) f).data(), StandardCharsets.UTF_8));
            closer.join(5_000);
        }
    }

    @Test void canBeTurnedOff() throws Exception {
        HttpServer s = start(ServerConfig.builder().http2(false));
        try (Raw c = new Raw(s.port())) {
            assertTrue(c.send("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n").read().status() >= 400);
        }
    }
}
