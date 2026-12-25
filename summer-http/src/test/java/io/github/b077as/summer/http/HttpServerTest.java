package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class HttpServerTest {
    private final List<HttpServer> servers = new ArrayList<>();

    @AfterEach void stopAll() { servers.forEach(HttpServer::close); servers.clear(); }

    private HttpServer start(Handler h) throws IOException { return start(h, b -> { }); }

    private HttpServer start(Handler h, Consumer<ServerConfig.Builder> tweak) throws IOException {
        ServerConfig.Builder b = ServerConfig.builder().host("127.0.0.1").port(0).loops(2).shutdownGrace(Duration.ofSeconds(2));
        tweak.accept(b);
        HttpServer s = HttpServer.start(b.build(), h);
        servers.add(s);
        return s;
    }

    /** method, raw path, raw query and body length: enough to see what the engine delivered. */
    private static final Handler ECHO = x -> {
        Request r = x.request();
        x.response().text(r.method() + " " + r.rawPath() + (r.rawQuery() == null ? "" : "?" + r.rawQuery()) + " body=" + r.body().length);
    };

    // ------------------------------------------------------------------ basics

    @Test void helloAndEngineManagedHeaders() throws Exception {
        HttpServer s = start(x -> x.response().text("Hello, World!"));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals(200, r.status());
            assertEquals("Hello, World!", r.text());
            assertEquals("13", r.header("content-length"));
            assertEquals("text/plain; charset=utf-8", r.header("content-type"));
            assertTrue(r.header("date").endsWith(" GMT"), r.header("date"));
            assertTrue(r.header("date").matches("[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT"), "HTTP-date needs a 2-digit day: " + r.header("date"));
            assertNull(r.header("server"), "no server banner by default");
            assertNull(r.header("connection"), "keep-alive is the default and needs no header");
        }
    }

    @Test void requestFieldsReachTheHandler() throws Exception {
        AtomicReference<Request> seen = new AtomicReference<>();
        HttpServer s = start(x -> { seen.set(x.request()); x.response().status(201).header("X-Mine", "1").body("ok"); });
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("POST /a%20b/c?x=1&y=%32 HTTP/1.1\r\nHost: t\r\nX-Token: abc\r\nContent-Length: 4\r\n\r\ndata").read();
            assertEquals(201, r.status());
            assertEquals("1", r.header("x-mine"));
        }
        Request q = seen.get();
        assertEquals(Method.POST, q.method());
        assertEquals("/a%20b/c", q.rawPath(), "raw, still percent-encoded: normalization is the router's job");
        assertEquals("x=1&y=%32", q.rawQuery());
        assertEquals("abc", q.headers().first("X-Token"));
        assertEquals("data", q.bodyText());
        assertNotNull(q.remoteAddress());
    }

    @Test void keepAliveServesManyRequestsOnOneConnection() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            for (int i = 0; i < 50; i++) assertEquals("GET /" + i + " body=0", c.send(Raw.get("/" + i)).read().text());
        }
        assertEquals(50, s.requestsServed());
    }

    @Test void pipelinedRequestsAreAnsweredInOrderEvenWhenTheFirstIsSlow() throws Exception {
        HttpServer s = start(x -> {
            if (x.request().rawPath().equals("/slow")) { try { Thread.sleep(200); } catch (InterruptedException e) { throw new RuntimeException(e); } }
            x.response().text(x.request().rawPath());
        });
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/slow") + Raw.get("/fast1") + Raw.get("/fast2"));
            assertEquals("/slow", c.read().text());
            assertEquals("/fast1", c.read().text());
            assertEquals("/fast2", c.read().text());
        }
    }

    @Test void aRequestDrippedOneByteAtATimeIsParsed() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            c.drip("POST /slow?a=b HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\n\r\nhello", 1);
            assertEquals("POST /slow?a=b body=5", c.read().text());
            c.drip(Raw.get("/again"), 0);
            assertEquals("GET /again body=0", c.read().text());
        }
    }

    // ------------------------------------------------------------------ bodies

    @Test void largeBodyWithContentLength() throws Exception {
        HttpServer s = start(ECHO);
        byte[] body = new byte[600_000];
        try (Raw c = new Raw(s.port())) {
            c.send("POST /up HTTP/1.1\r\nHost: t\r\nContent-Length: 600000\r\n\r\n").send(body);
            assertEquals("POST /up body=600000", c.read().text());
        }
    }

    @Test void chunkedBodyWholeAndDripped() throws Exception {
        HttpServer s = start(x -> x.response().text(x.request().bodyText()));
        String req = "POST / HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        try (Raw c = new Raw(s.port())) {
            assertEquals("hello world", c.send(req).read().text());
            assertEquals("hello world", c.drip(req, 0).read().text());
        }
    }

    @Test void expectContinueGetsAnInterimResponseThenTheFinalOne() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            c.send("POST /e HTTP/1.1\r\nHost: t\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n");
            assertEquals(100, c.read().status());
            assertEquals("POST /e body=3", c.send("abc").read().text());
        }
    }

    @Test void http10ClientsGetNoInterimResponse() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            c.send("POST /e HTTP/1.0\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\n");
            Thread.sleep(100);
            assertEquals("POST /e body=3", c.send("abc").read().text());
        }
    }

    @Test void aClientBusyUploadingStillGetsTheRefusal() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 20000000\r\n\r\n");
            for (int i = 0; i < 200; i++) c.send(new byte[100_000]);       // it looks for an answer only after all this
            assertEquals(413, c.read().status());
            assertTrue(c.serverCloses());
        }
        try (Raw c = new Raw(s.port())) {
            assertEquals(400, c.send("nonsense\r\n\r\n").read().status());
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (s.activeConnections() > 0 && System.nanoTime() < end) Thread.sleep(50);
            assertEquals(0, s.activeConnections(), "it does not wait for ever for the client to close");
        }
    }

    @Test void oversizedBodyIsRefusedBeforeItIsReadAndTheConnectionCloses() throws Exception {
        HttpServer s = start(ECHO, b -> b.maxBodyBytes(100));
        try (Raw c = new Raw(s.port())) {
            assertEquals(413, c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 101\r\n\r\n").read().status());
            assertTrue(c.serverCloses());
        }
        try (Raw c = new Raw(s.port())) {
            c.send("POST / HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n").send("c8\r\n" + "x".repeat(200) + "\r\n0\r\n\r\n");
            assertEquals(413, c.read().status(), "chunked bodies are capped as well");
        }
    }

    // ------------------------------------------------------------------ response framing

    @Test void headHasContentLengthButNoBody() throws Exception {
        HttpServer s = start(x -> x.response().text("hello"));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("HEAD / HTTP/1.1\r\nHost: t\r\n\r\n").read(true);
            assertEquals("5", r.header("content-length"));
            assertEquals(0, r.body().length);
            assertEquals("hello", c.send(Raw.get("/")).read().text(), "connection is still in sync after HEAD");
        }
    }

    @Test void noContentHasNeitherLengthNorBody() throws Exception {
        HttpServer s = start(x -> x.response().status(204));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals(204, r.status());
            assertNull(r.header("content-length"));
        }
    }

    @Test void connectionCloseAndHttp10() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("GET / HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n").read();
            assertEquals("close", r.header("connection"));
            assertTrue(c.serverCloses());
        }
        try (Raw c = new Raw(s.port())) {
            c.send("GET / HTTP/1.0\r\n\r\n").read();
            assertTrue(c.serverCloses(), "HTTP/1.0 without keep-alive closes");
        }
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n").read();
            assertEquals("keep-alive", r.header("connection"));
            assertEquals(200, c.send("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n").read().status());
        }
    }

    @Test void largeResponseToASlowReaderExercisesWriteBackpressure() throws Exception {
        byte[] big = new byte[8 * 1024 * 1024];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 31);
        HttpServer s = start(x -> x.response().body(big));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/big"));
            Thread.sleep(500);                                  // let the server fill every socket buffer and park its handler
            Raw.Resp r = c.read();
            assertArrayEquals(big, r.body());
            assertEquals(200, c.send(Raw.get("/again")).read().status(), "connection usable afterwards");
        }
    }

    @Test void aClientThatKeepsReadingMayTakeLongerThanTheWriteTimeout() throws Exception {
        byte[] big = new byte[20_000_000];
        HttpServer s = start(x -> x.response().body(big), b -> b.writeTimeout(Duration.ofMillis(700)));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/big")).readHead();
            byte[] part = new byte[1_000_000];
            for (int i = 0; i < 20; i++) {
                assertEquals(part.length, c.stream().readNBytes(part, 0, part.length), "part " + i);
                Thread.sleep(100);
            }
        }
    }

    @Test void aLargeBodyIsNotCopiedAgainForEveryPieceTheClientTakes() throws Exception {
        byte[] big = new byte[128 << 20];
        HttpServer s = start(x -> x.response().body(big));
        java.net.Socket slow = new java.net.Socket();
        slow.setReceiveBufferSize(16 * 1024);
        slow.connect(new InetSocketAddress("127.0.0.1", s.port()));
        try (Raw c = new Raw(slow)) {
            c.send(Raw.get("/big")).readHead();
            Duration before = ProcessHandle.current().info().totalCpuDuration().orElseThrow();
            byte[] part = new byte[64 * 1024];
            for (int i = 0; i < 2048; i++) {
                assertEquals(part.length, c.stream().readNBytes(part, 0, part.length));
                if (i % 2 == 0) Thread.sleep(1);
            }
            long used = ProcessHandle.current().info().totalCpuDuration().orElseThrow().minus(before).toMillis();
            assertTrue(used < 1500, "128 MB took " + used + " ms of CPU");
        }
    }

    @Test void aResponseLargerThanTheSocketBufferLeavesAnInlineHandler() throws Exception {
        byte[] big = new byte[20_000_000];
        HttpServer s = start(x -> x.response().body(big), b -> b.executor(Runnable::run).writeTimeout(Duration.ofSeconds(4)));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/big"));
            Thread.sleep(200);
            assertEquals(big.length, c.read().body().length);
        }
    }

    @Test void aClientThatNeverReadsIsCutOffAfterTheWriteTimeout() throws Exception {
        HttpServer s = start(x -> x.response().body(new byte[96 * 1024 * 1024]), b -> b.writeTimeout(Duration.ofMillis(500)));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/huge"));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (s.timeouts() == 0 && System.nanoTime() < end) Thread.sleep(50);
            assertTrue(s.timeouts() >= 1, "write timeout should have fired");
            while (s.activeConnections() > 0 && System.nanoTime() < end) Thread.sleep(50);
            assertEquals(0, s.activeConnections());
        }
        // and the server is still fine
        HttpServer other = start(ECHO);
        try (Raw c = new Raw(other.port())) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
    }

    // ------------------------------------------------------------------ rejection: malformed input and smuggling

    @Test void malformedRequestGets400AndTheConnectionCloses() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        HttpServer s = start(x -> handled.incrementAndGet());
        try (Raw c = new Raw(s.port())) {
            assertEquals(400, c.send("GET / HTTP/1.1\nHost: t\n\n").read().status());
            assertTrue(c.serverCloses());
        }
        assertEquals(0, handled.get());
        assertEquals(1, s.rejectedRequests());
    }

    @Test void smugglingShapedRequestsNeverReachTheHandler() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        HttpServer s = start(x -> handled.incrementAndGet());
        String[] attacks = {
                "POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 4\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\nGET /admin HTTP/1.1\r\nHost: t\r\n\r\n",
                "POST / HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\n0\r\n\r\n",
                "POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\nhello!",
                "POST / HTTP/1.1\r\nHost: t\r\nTransfer-Encoding : chunked\r\n\r\n0\r\n\r\n",
                "GET / HTTP/1.1\r\nHost: t\r\n X-Folded: yes\r\n\r\n",
        };
        for (String a : attacks) {
            try (Raw c = new Raw(s.port())) {
                Raw.Resp r = c.send(a).read();
                assertTrue(r.status() == 400 || r.status() == 501, "status " + r.status() + " for " + a.replace("\r\n", "|"));
                assertTrue(c.serverCloses());
            }
        }
        assertEquals(0, handled.get(), "not even one smuggled request may be dispatched");
    }

    @Test void limitsGive431And414() throws Exception {
        HttpServer s = start(ECHO, b -> b.maxHeaderCount(5).maxRequestLine(100).maxHeaderBytes(400));
        try (Raw c = new Raw(s.port())) {
            assertEquals(414, c.send("GET /" + "a".repeat(200) + " HTTP/1.1\r\nHost: t\r\n\r\n").read().status());
        }
        try (Raw c = new Raw(s.port())) {
            StringBuilder h = new StringBuilder("GET / HTTP/1.1\r\nHost: t\r\n");
            for (int i = 0; i < 6; i++) h.append("X-").append(i).append(": v\r\n");
            assertEquals(431, c.send(h + "\r\n").read().status());
        }
        try (Raw c = new Raw(s.port())) {      // header bytes arrive without ever ending the head: must be cut off, not buffered forever
            c.send("GET / HTTP/1.1\r\nHost: t\r\nX-Big: " + "v".repeat(2000));
            assertEquals(431, c.read().status());
        }
    }

    @Test void unknownMethodAndVersion() throws Exception {
        HttpServer s = start(ECHO);
        try (Raw c = new Raw(s.port())) { assertEquals(501, c.send("TRACE / HTTP/1.1\r\nHost: t\r\n\r\n").read().status()); }
        try (Raw c = new Raw(s.port())) { assertEquals(505, c.send("GET / HTTP/2.0\r\nHost: t\r\n\r\n").read().status()); }
        try (Raw c = new Raw(s.port())) { assertEquals(417, c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 1\r\nExpect: magic\r\n\r\n").read().status()); }
    }

    @Test void aParserErrorAfterPipelinedRequestsIsAnsweredLast() throws Exception {
        HttpServer s = start(x -> x.response().text("ok"));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/1") + Raw.get("/2") + "GET / HTTP/1.1\nHost: t\n\n");
            assertEquals(200, c.read().status());
            assertEquals(200, c.read().status());
            assertEquals(400, c.read().status());
            assertTrue(c.serverCloses());
        }
    }

    @Test void pipelineAbuseIsCutOff() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer s = start(x -> { try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { } x.response().text("late"); },
                b -> b.maxPipeline(4));
        try (Raw c = new Raw(s.port())) {
            StringBuilder many = new StringBuilder();
            for (int i = 0; i < 40; i++) many.append(Raw.get("/" + i));
            c.send(many.toString());
            assertTrue(c.serverCloses(), "a client queueing 40 requests behind a stuck handler loses its connection");
        } finally { release.countDown(); }
    }

    // ------------------------------------------------------------------ handler failures

    @Test void anInterruptedThreadIsNotHandedToTheNextRequest() throws Exception {
        List<Boolean> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer s = start(x -> {
            seen.add(Thread.currentThread().isInterrupted());
            switch (x.request().rawPath()) {
                case "/handler" -> Thread.currentThread().interrupt();
                case "/stream" -> x.response().stream(out -> Thread.currentThread().interrupt());
                case "/events" -> x.response().events(events -> { throw new InterruptedException(); });
                default -> { }
            }
        });
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/handler") + Raw.get("/stream") + Raw.get("/events") + Raw.get("/"));
            for (int i = 0; i < 4; i++) assertEquals(200, c.read().status());
        }
        assertEquals(List.of(false, false, false, false), seen);
    }

    /** A filter that refuses after the route has run, say. */
    @Test void whatIsSetAfterASocketTakesItsPlace(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path file = java.nio.file.Files.writeString(dir.resolve("f"), "f");
        HttpServer s = start(x -> {
            Response r = x.response().webSocket(new SocketHandler() { });
            switch (x.request().rawPath()) {
                case "/status" -> r.status(403);
                case "/body" -> r.body((byte[]) null);
                case "/text" -> r.text("no");
                case "/stream" -> r.stream(out -> out.write('n'));
                case "/events" -> r.events(events -> events.send("n"));
                case "/file" -> r.file(file);
                default -> { }
            }
        });
        for (String path : new String[] {"/status", "/body", "/text", "/stream", "/events", "/file", "/"}) {
            try (Raw c = new Raw(s.port())) {
                c.send("GET " + path + " HTTP/1.1\r\nHost: t\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n");
                assertEquals(path.equals("/status") ? 403 : path.equals("/") ? 101 : 200, c.readHead().status(), path);
            }
        }
    }

    @Test void aFailingHandlerGivesAGeneric500AndKeepsTheConnection() throws Exception {
        AtomicInteger n = new AtomicInteger();
        HttpServer s = start(x -> { if (n.getAndIncrement() == 0) throw new IllegalStateException("secret internal detail"); x.response().text("fine"); });
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals(500, r.status());
            assertEquals("Internal Server Error", r.text());
            assertFalse(r.text().contains("secret"));
            assertEquals("fine", c.send(Raw.get("/")).read().text());
        }
    }

    @Test void headerInjectionInAResponseIsRefused() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Response().header("X-A", "ok\r\nSet-Cookie: pwned=1"));
        assertThrows(IllegalArgumentException.class, () -> new Response().header("X-A\r\nB", "v"));
        assertThrows(IllegalArgumentException.class, () -> new Response().header("Content-Length", "5"), "framing headers belong to the engine");
        assertThrows(IllegalArgumentException.class, () -> new Response().header("Transfer-Encoding", "chunked"));
        HttpServer s = start(x -> x.response().header("X-Evil", "a\r\nSet-Cookie: pwned=1"));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals(500, r.status());
            assertNull(r.header("set-cookie"));
        }
    }

    // ------------------------------------------------------------------ timeouts and connection limits

    @Test void slowHeadersAreCutOffWith408() throws Exception {
        HttpServer s = start(ECHO, b -> b.headerTimeout(Duration.ofMillis(300)));
        try (Raw c = new Raw(s.port())) {
            c.send("GET / HTTP/1.1\r\nHost: t\r\nX-Slow: ");     // never finishes
            Raw.Resp r = c.read();
            assertTrue(r == null || r.status() == 408);
            assertTrue(c.serverCloses());
        }
        assertTrue(s.timeouts() >= 1);
    }

    @Test void slowBodyIsCutOff() throws Exception {
        HttpServer s = start(ECHO, b -> b.bodyTimeout(Duration.ofMillis(300)));
        try (Raw c = new Raw(s.port())) {
            c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 10\r\n\r\nabc");
            Raw.Resp r = c.read();
            assertTrue(r == null || r.status() == 408);
            assertTrue(c.serverCloses());
        }
    }

    @Test void idleKeepAliveConnectionsAreClosed() throws Exception {
        HttpServer s = start(ECHO, b -> b.idleTimeout(Duration.ofMillis(300)));
        try (Raw c = new Raw(s.port())) {
            assertEquals(200, c.send(Raw.get("/")).read().status());
            assertTrue(c.serverCloses());
        }
    }

    @Test void connectionsBeyondTheLimitAreRefused() throws Exception {
        HttpServer s = start(ECHO, b -> b.maxConnections(2));
        try (Raw a = new Raw(s.port()); Raw b = new Raw(s.port())) {
            assertEquals(200, a.send(Raw.get("/")).read().status());
            assertEquals(200, b.send(Raw.get("/")).read().status());
            try (Raw third = new Raw(s.port())) {
                third.send(Raw.get("/"));
                assertTrue(third.serverCloses());
            }
            assertEquals(1, s.refusedConnections());
            assertEquals(200, a.send(Raw.get("/")).read().status(), "existing connections are unaffected");
        }
    }

    private static Raw from(String address, int port) throws IOException {
        return new Raw(new java.net.Socket("127.0.0.1", port, java.net.InetAddress.getByName(address), 0));
    }

    /** Waits until nothing is counted any more: closing is seen by another thread. */
    private static void nothingCounted(HttpServer s) throws InterruptedException {
        for (int i = 0; i < 100 && s.countedAddresses() > 0; i++) Thread.sleep(20);
        assertEquals(0, s.countedAddresses(), "an address is still counted after its connections are gone");
    }

    @Test void oneAddressCannotTakeAllConnections() throws Exception {
        HttpServer s = start(ECHO, b -> b.maxConnectionsPerAddress(2, "127.0.0.3", "10.0.0.0/8"));
        try (Raw a = from("127.0.0.1", s.port())) {
            assertEquals(200, a.send(Raw.get("/")).read().status());
            try (Raw b = from("127.0.0.1", s.port())) {
                assertEquals(200, b.send(Raw.get("/")).read().status());
                try (Raw third = from("127.0.0.1", s.port()); Raw other = from("127.0.0.2", s.port())) {
                    assertTrue(third.serverCloses());
                    assertEquals(200, other.send(Raw.get("/")).read().status(), "somebody else still gets in");
                }
                assertEquals(1, s.refusedConnections());
                assertEquals(200, a.send(Raw.get("/")).read().status(), "existing connections are unaffected");
                try (Raw p = from("127.0.0.3", s.port()); Raw q = from("127.0.0.3", s.port()); Raw r = from("127.0.0.3", s.port())) {
                    for (Raw proxy : List.of(p, q, r)) assertEquals(200, proxy.send(Raw.get("/")).read().status(), "not counted");
                }
            }
            for (int i = 0; i < 20; i++) {                    // each gives its place back
                for (int wait = 0; wait < 200 && s.activeConnections() > 1; wait++) Thread.sleep(10);
                assertEquals(1, s.activeConnections());
                try (Raw next = from("127.0.0.1", s.port())) { assertEquals(200, next.send(Raw.get("/")).read().status()); }
            }
        }
        nothingCounted(s);
    }

    @Test void anIpv6ClientIsItsNetwork() throws Exception {
        java.util.function.Function<String, Object> client = ip -> HttpServer.client(new java.net.InetSocketAddress(IpLiteral.address(ip), 1));
        assertEquals(client.apply("2001:db8:1:2::1"), client.apply("2001:db8:1:2:ffff::9"));
        assertNotEquals(client.apply("2001:db8:1:2::1"), client.apply("2001:db8:1:3::1"));
        assertNotEquals(client.apply("192.0.2.1"), client.apply("192.0.2.2"));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxConnectionsPerAddress(0));
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().maxConnectionsPerAddress(5, "proxy.example"));
    }

    // ------------------------------------------------------------------ concurrency and lifecycle

    @Test void manyConcurrentClients() throws Exception {
        HttpServer s = start(ECHO);
        int clients = 200, perClient = 20;
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < clients; i++) {
                int id = i;
                fs.add(ex.submit(() -> {
                    int ok = 0;
                    try (Raw c = new Raw(s.port())) {
                        for (int j = 0; j < perClient; j++) {
                            if (c.send(Raw.get("/c" + id + "/" + j)).read().text().equals("GET /c" + id + "/" + j + " body=0")) ok++;
                        }
                    }
                    return ok;
                }));
            }
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(60, TimeUnit.SECONDS);
            assertEquals(clients * perClient, total);
        }
        assertEquals(clients * perClient, s.requestsServed());
    }

    @Test void interoperatesWithTheJdkHttpClient() throws Exception {
        HttpServer s = start(ECHO);
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/jdk?q=1")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertEquals("GET /jdk?q=1 body=0", r.body());
        HttpResponse<String> p = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/post"))
                .POST(HttpRequest.BodyPublishers.ofString("x".repeat(5000))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("POST /post body=5000", p.body());
        List<java.util.concurrent.CompletableFuture<HttpResponse<String>>> fs = new ArrayList<>();
        for (int i = 0; i < 50; i++) fs.add(client.sendAsync(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + s.port() + "/n" + i)).build(), HttpResponse.BodyHandlers.ofString()));
        for (var f : fs) assertEquals(200, f.get(10, TimeUnit.SECONDS).statusCode());
    }

    @Test void gracefulShutdownLetsARunningRequestFinishAndRefusesNewOnes() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        HttpServer s = start(x -> {
            started.countDown();
            try { Thread.sleep(400); } catch (InterruptedException ignored) { }
            x.response().text("done");
        });
        int port = s.port();
        try (Raw c = new Raw(port)) {
            c.send(Raw.get("/slow"));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            Thread closer = Thread.ofVirtual().start(s::close);
            Raw.Resp r = c.read();
            assertEquals("done", r.text());
            assertEquals("close", r.header("connection"), "a draining server tells the client not to reuse the connection");
            closer.join(5000);
        }
        assertThrows(IOException.class, () -> { try (Raw late = new Raw(port)) { late.send(Raw.get("/")); assertNull(late.read()); } });
    }

    @Test void aGraceWithoutEndLetsRequestsFinish() throws Exception {
        for (Duration grace : List.of(Duration.ofNanos(Long.MAX_VALUE), java.time.temporal.ChronoUnit.FOREVER.getDuration())) {
            CountDownLatch started = new CountDownLatch(1);
            HttpServer s = start(x -> {
                started.countDown();
                Thread.sleep(300);
                x.response().text("done");
            }, b -> b.shutdownGrace(grace));
            try (Raw c = new Raw(s.port())) {
                c.send(Raw.get("/"));
                assertTrue(started.await(2, TimeUnit.SECONDS));
                Thread closer = Thread.ofVirtual().start(s::close);
                assertEquals("done", c.read().text());
                assertTrue(closer.join(Duration.ofSeconds(5)));
            }
        }
    }

    @Test void inlineExecutorRunsTheHandlerOnTheLoopThread() throws Exception {
        AtomicReference<String> thread = new AtomicReference<>();
        HttpServer s = start(x -> { thread.set(Thread.currentThread().getName()); x.response().text("x"); }, b -> b.executor(Runnable::run));
        try (Raw c = new Raw(s.port())) { c.send(Raw.get("/")).read(); }
        assertTrue(thread.get().startsWith("summer-http-loop-"), thread.get());
    }

    @Test void handlersRunOnVirtualThreadsByDefault() throws Exception {
        AtomicReference<Boolean> virtual = new AtomicReference<>();
        HttpServer s = start(x -> { virtual.set(Thread.currentThread().isVirtual()); x.response().text("x"); });
        try (Raw c = new Raw(s.port())) { c.send(Raw.get("/")).read(); }
        assertEquals(Boolean.TRUE, virtual.get());
    }

    // ------------------------------------------------------------------ the loop and a handler at the same moment

    /** Stands in for the selector's key, so that a test decides what happens in between. */
    private static final class Key extends SelectionKey {
        final AtomicInteger ops = new AtomicInteger(OP_READ);
        Runnable beforeSwitchingOff = () -> { };

        @Override public SelectableChannel channel() { return null; }
        @Override public Selector selector() { return null; }
        @Override public boolean isValid() { return true; }
        @Override public void cancel() { }
        @Override public int interestOps() { return ops.get(); }
        @Override public SelectionKey interestOps(int v) { ops.set(v); return this; }
        @Override public int interestOpsOr(int v) { return ops.getAndUpdate(o -> o | v); }
        @Override public int interestOpsAnd(int v) { beforeSwitchingOff.run(); return ops.getAndUpdate(o -> o & v); }
        @Override public int readyOps() { return OP_READ; }
    }

    private static SocketChannel accepted(ServerSocketChannel listener, SocketChannel client) throws IOException {
        client.connect(listener.getLocalAddress());
        SocketChannel accepted = listener.accept();
        accepted.configureBlocking(false);
        return accepted;
    }

    @Test void aHandlerThatIsDoneWhileReadingIsBeingPausedDoesNotLeaveItPaused() throws Exception {
        List<Runnable> tasks = new ArrayList<>();
        ServerConfig cfg = ServerConfig.builder().host("127.0.0.1").port(0).maxBodyBytes(100).executor(tasks::add).build();
        try (HttpServer s = HttpServer.start(cfg, ECHO);
             ServerSocketChannel listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             SocketChannel client = SocketChannel.open();
             SocketChannel channel = accepted(listener, client)) {
            Connection c = new Connection(new EventLoop(cfg, s), channel, cfg, s, null);
            Key key = new Key();
            c.key = key;
            key.beforeSwitchingOff = () -> tasks.removeFirst().run();
            byte[] two = ("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 60\r\n\r\n" + "a".repeat(60)).repeat(2).getBytes(StandardCharsets.US_ASCII);
            c.onData(two, 0, two.length);
            assertTrue(tasks.isEmpty(), "both were answered");
            assertTrue(c.isIdle());
            assertEquals(SelectionKey.OP_READ, key.ops.get(), "nobody else would switch reading on again");
        }
    }

    @Test void theLoopDoesNotReadASocketThatWasHandedOn() throws Exception {
        ServerConfig cfg = ServerConfig.builder().host("127.0.0.1").port(0).build();
        try (HttpServer s = HttpServer.start(cfg, ECHO);
             ServerSocketChannel listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             SocketChannel client = SocketChannel.open();
             SocketChannel channel = accepted(listener, client)) {
            EventLoop loop = new EventLoop(cfg, s);
            Connection c = new Connection(loop, channel, cfg, s, null);
            c.key = new Key();
            Request r = new Request(Method.GET, "/", "/", null, false, new Headers(), new byte[0], null, null);
            c.upgrade(new byte[] {'x'}, new SocketHandler() { }, r, new WsUpgrade.Accepted(new byte[0], null, false));
            assertEquals(1, client.read(ByteBuffer.allocate(1)), "it has a thread of its own by now");
            Thread reading = Thread.ofPlatform().daemon().start(() -> {      // the key was readable a moment ago
                try { loop.onReadable(c); } catch (IOException ignored) { }
            });
            assertTrue(reading.join(Duration.ofSeconds(2)), "the loop hangs, and every connection on it");
        }
    }

    @Test void aConnectionThatReachesALoopTooLateIsClosed() throws Exception {
        ServerConfig cfg = ServerConfig.builder().host("127.0.0.1").port(0).build();
        try (HttpServer s = HttpServer.start(cfg, ECHO);
             ServerSocketChannel listener = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0));
             SocketChannel client = SocketChannel.open();
             SocketChannel channel = accepted(listener, client)) {
            EventLoop loop = new EventLoop(cfg, s);
            loop.stop();
            loop.run();
            loop.add(channel);
            assertFalse(channel.isOpen());
        }
    }
}
