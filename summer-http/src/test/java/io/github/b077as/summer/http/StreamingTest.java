package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class StreamingTest {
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

    // ------------------------------------------------------------------ chunked streaming

    @Test void chunkedStreamKeepsTheConnectionUsable() throws Exception {
        HttpServer s = start(x -> x.response().contentType("text/plain").stream(out -> {
            out.write("hello ".getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.write("world".getBytes(StandardCharsets.UTF_8));
        }));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals("hello world", r.text());
            assertEquals("chunked", r.header("transfer-encoding"));
            assertNull(r.header("content-length"));
            assertEquals("hello world", c.send(Raw.get("/")).read().text(), "same connection, still in sync");
        }
    }

    @Test void flushPushesDataToTheClientBeforeTheBodyIsFinished() throws Exception {
        CountDownLatch clientSawFirstEvent = new CountDownLatch(1);
        HttpServer s = start(x -> x.response().contentType("text/event-stream").stream(out -> {
            out.write("data: 1\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try { assertTrue(clientSawFirstEvent.await(5, TimeUnit.SECONDS), "the client must see event 1 while the stream is still open"); }
            catch (InterruptedException e) { throw new IOException(e); }
            out.write("data: 2\n\n".getBytes(StandardCharsets.UTF_8));
        }));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/events"));
            assertEquals(200, c.readHead().status());
            assertEquals("data: 1\n\n", new String(c.readChunk(), StandardCharsets.UTF_8));
            clientSawFirstEvent.countDown();
            assertEquals("data: 2\n\n", new String(c.readChunk(), StandardCharsets.UTF_8));
            assertNull(c.readChunk());
        }
    }

    @Test void aBigStreamToASlowReaderIsDeliveredIntact() throws Exception {
        byte[] block = new byte[64 * 1024];
        for (int i = 0; i < block.length; i++) block[i] = (byte) (i * 7);
        HttpServer s = start(x -> x.response().stream(out -> { for (int i = 0; i < 80; i++) out.write(block); }));   // 5 MB
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/big"));
            Thread.sleep(300);
            Raw.Resp r = c.read();
            assertEquals(80 * block.length, r.body().length);
            for (int i = 0; i < 80; i++) assertArrayEquals(block, java.util.Arrays.copyOfRange(r.body(), i * block.length, (i + 1) * block.length));
        }
    }

    @Test void aStreamerThatFailsAfterTheHeadClosesTheConnectionButNotTheServer() throws Exception {
        HttpServer s = start(x -> x.response().stream(out -> { out.write("partial".getBytes(StandardCharsets.UTF_8)); out.flush(); throw new IOException("boom"); }));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/"));
            assertEquals(200, c.readHead().status());
            assertEquals("partial", new String(c.readChunk(), StandardCharsets.UTF_8));
            assertTrue(c.serverCloses(), "an unfinished chunked body must not look complete: the connection is closed without the last chunk");
        }
        try (Raw c = new Raw(s.port())) { assertEquals(200, c.send(Raw.get("/")).readHead().status()); }
    }

    /** An event stream kept in a list for others to send to, say. */
    @Test void whoKeptTheStreamCannotWriteIntoTheNextResponse() throws Exception {
        AtomicReference<OutputStream> kept = new AtomicReference<>();
        AtomicReference<EventStream> events = new AtomicReference<>();
        HttpServer s = start(x -> {
            switch (x.request().rawPath()) {
                case "/chunked" -> x.response().stream(out -> { kept.set(out); out.write('a'); });
                case "/fixed" -> x.response().stream(1, out -> { kept.set(out); out.write('a'); });
                case "/events" -> x.response().events(e -> { events.set(e); e.send("a"); });
                default -> x.response().text("second");
            }
        });
        try (Raw c = new Raw(s.port())) {
            for (String path : new String[] {"/chunked", "/fixed"}) {
                assertEquals("a", c.send(Raw.get(path)).read().text());
                assertThrows(IOException.class, () -> { kept.get().write(new byte[10_000]); }, path);
                assertThrows(IOException.class, () -> { kept.get().write('b'); }, path);
                assertThrows(IOException.class, () -> kept.get().flush(), path);
                assertEquals("second", c.send(Raw.get("/2")).read().text(), path);
            }
            assertEquals("data: a\n\n", c.send(Raw.get("/events")).read().text());
            assertThrows(IOException.class, () -> events.get().send("late"));
            assertEquals("second", c.send(Raw.get("/2")).read().text());
        }
    }

    @Test void whoWritesWhileTheStreamEndsDoesNotBreakItsFraming() throws Exception {
        AtomicReference<OutputStream> kept = new AtomicReference<>();
        HttpServer s = start(x -> {
            if (x.request().rawPath().equals("/stream")) x.response().stream(out -> { kept.set(out); out.write('a'); Thread.yield(); });
            else x.response().text("second");
        });
        var done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread other = Thread.ofPlatform().start(() -> {
            while (!done.get()) {
                OutputStream out = kept.get();
                if (out == null) continue;
                try {
                    out.write('x');
                    out.flush();
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000);     // or it would keep the lock to itself
                } catch (IOException ended) {
                    kept.compareAndSet(out, null);
                }
            }
        });
        try (Raw c = new Raw(s.port())) {
            for (int i = 0; i < 300; i++) {
                assertTrue(c.send(Raw.get("/stream")).read().text().matches("[ax]+"), "request " + i);
                assertEquals("second", c.send(Raw.get("/2")).read().text(), "request " + i);
            }
        } finally {
            done.set(true);
            other.join();
        }
    }

    @Test void nothingFollowsAStreamThatTimedOutEvenIfItsWriterIgnoresThat() throws Exception {
        int size = 20_000_000;
        BodyWriter careless = out -> {
            try { out.write(new byte[size]); } catch (IOException ignored) { }
        };
        HttpServer s = start(x -> {
            switch (x.request().rawPath()) {
                case "/fixed" -> x.response().stream(size, careless);
                case "/chunked" -> x.response().stream(careless);
                default -> x.response().text("second");
            }
        }, b -> b.writeTimeout(Duration.ofSeconds(1)));
        for (String path : new String[] {"/fixed", "/chunked"}) {
            long before = s.timeouts();
            try (Raw c = new Raw(s.port())) {
                c.send(Raw.get(path) + Raw.get("/2"));
                while (s.timeouts() == before) Thread.sleep(10);
                var all = new ByteArrayOutputStream();
                c.socket.setSoTimeout(1000);
                try { c.stream().transferTo(all); } catch (IOException timeoutOrReset) { }
                assertFalse(all.toString(StandardCharsets.ISO_8859_1).contains("second"), path + " was followed by the next response");
            }
        }
    }

    // ------------------------------------------------------------------ fixed-length streaming

    @Test void streamWithAKnownLengthUsesContentLength() throws Exception {
        HttpServer s = start(x -> x.response().stream(11, out -> { out.write("hello ".getBytes(StandardCharsets.UTF_8)); out.write("world".getBytes(StandardCharsets.UTF_8)); }));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals("11", r.header("content-length"));
            assertNull(r.header("transfer-encoding"));
            assertEquals("hello world", r.text());
            assertEquals(200, c.send(Raw.get("/")).read().status());
        }
    }

    @Test void writingTheWrongNumberOfBytesClosesTheConnection() throws Exception {
        HttpServer tooFew = start(x -> x.response().stream(10, out -> out.write("abc".getBytes(StandardCharsets.UTF_8))));
        try (Raw c = new Raw(tooFew.port())) {
            c.send(Raw.get("/"));
            assertEquals("10", c.readHead().header("content-length"));
            assertTrue(c.drainsToClose(), "3 of 10 bytes were written: the client must see a short body, then the close");
        }
        HttpServer tooMany = start(x -> x.response().stream(3, out -> out.write("abcdef".getBytes(StandardCharsets.UTF_8))));
        try (Raw c = new Raw(tooMany.port())) {
            c.send(Raw.get("/"));
            c.readHead();
            assertTrue(c.drainsToClose());
        }
    }

    @Test void http10ClientsGetACloseDelimitedBody() throws Exception {
        HttpServer s = start(x -> x.response().stream(out -> out.write("old school".getBytes(StandardCharsets.UTF_8))));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\n").read();
            assertEquals("old school", r.text());
            assertNull(r.header("transfer-encoding"));
            assertNull(r.header("content-length"));
            assertEquals("close", r.header("connection"), "no framing means the only delimiter is the close");
        }
    }

    @Test void headDoesNotRunTheWriter() throws Exception {
        AtomicInteger ran = new AtomicInteger();
        HttpServer s = start(x -> x.response().stream(5, out -> { ran.incrementAndGet(); out.write(new byte[5]); }));
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("HEAD / HTTP/1.1\r\nHost: t\r\n\r\n").read(true);
            assertEquals("5", r.header("content-length"));
            assertEquals(0, r.body().length);
            assertEquals(200, c.send(Raw.get("/")).read().status(), "still in sync");
        }
        assertEquals(1, ran.get(), "only the GET ran the writer");
    }

    // ------------------------------------------------------------------ files

    @Test void filesAreSentWithContentLength(@TempDir Path dir) throws Exception {
        byte[] data = new byte[3 * 1024 * 1024 + 17];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 13);
        Path f = Files.write(dir.resolve("blob.bin"), data);
        Path empty = Files.write(dir.resolve("empty.bin"), new byte[0]);
        HttpServer s = start(x -> x.response().contentType("application/octet-stream").file(x.request().rawPath().equals("/empty") ? empty : f));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/blob"));
            Thread.sleep(200);                                      // slow reader: the transfer must park and resume
            Raw.Resp r = c.read();
            assertEquals(String.valueOf(data.length), r.header("content-length"));
            assertArrayEquals(data, r.body());
            assertEquals(0, c.send(Raw.get("/empty")).read().body().length);
            Raw.Resp head = c.send("HEAD /blob HTTP/1.1\r\nHost: t\r\n\r\n").read(true);
            assertEquals(String.valueOf(data.length), head.header("content-length"));
            assertEquals(200, c.send(Raw.get("/empty")).read().status());
        }
    }

    @Test void aFileThatIsGoneOrChangedAfterTheHandlerChoseItIsA500(@TempDir Path dir) throws Exception {
        HttpServer s = start(x -> {
            Path f = Files.writeString(dir.resolve("f"), "hello");
            x.response().file(f);
            if (x.request().rawPath().equals("/gone")) Files.delete(f);
            else Files.writeString(f, "longer than before");
        });
        try (Raw c = new Raw(s.port())) {
            assertEquals(500, c.send(Raw.get("/gone")).read().status());
            assertEquals(500, c.send(Raw.get("/changed")).read().status(), "and the connection goes on");
        }
    }

    @Test void aMissingFileIsRefusedWhenTheHandlerAsks(@TempDir Path dir) {
        assertThrows(IOException.class, () -> new Response().file(dir.resolve("nope")));
        assertThrows(IOException.class, () -> new Response().file(dir), "a directory is not a file");
    }

    // ------------------------------------------------------------------ listener

    private static final class Recorder implements ServerListener {
        final List<String> events = new CopyOnWriteArrayList<>();
        @Override public void connectionOpened(SocketAddress r) { events.add("open"); }
        @Override public void connectionClosed(SocketAddress r) { events.add("close"); }
        @Override public void requestCompleted(Request r, int status, long nanos) { assertTrue(nanos > 0); events.add("done " + r.method() + " " + r.rawPath() + " " + status); }
        @Override public void requestRejected(SocketAddress r, int status, String reason) { events.add("rejected " + status); }
        @Override public void timedOut(SocketAddress r, String phase) { events.add("timeout " + phase); }
    }

    private static void waitFor(java.util.function.BooleanSupplier c) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!c.getAsBoolean() && System.nanoTime() < end) Thread.sleep(20);
    }

    @Test void theListenerSeesConnectionsRequestsRejectionsAndTimeouts() throws Exception {
        Recorder rec = new Recorder();
        HttpServer s = start(x -> x.response().status(x.request().rawPath().equals("/missing") ? 404 : 200).text("x"),
                b -> b.listener(rec).headerTimeout(Duration.ofMillis(300)));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/ok")).read();
            c.send(Raw.get("/missing")).read();
        }
        try (Raw c = new Raw(s.port())) { c.send("GET / HTTP/1.1\nHost: t\n\n").read(); }
        try (Raw c = new Raw(s.port())) { c.send("GET / HTTP/1.1\r\nHost: t\r\nX: "); assertEquals(408, c.read().status()); assertTrue(c.drainsToClose()); }
        waitFor(() -> rec.events.stream().filter(e -> e.equals("close")).count() >= 3);
        assertEquals(3, rec.events.stream().filter(e -> e.equals("open")).count(), rec.events.toString());
        assertTrue(rec.events.contains("done GET /ok 200"), rec.events.toString());
        assertTrue(rec.events.contains("done GET /missing 404"), rec.events.toString());
        assertTrue(rec.events.contains("rejected 400"), rec.events.toString());
        assertTrue(rec.events.contains("timeout header"), rec.events.toString());
    }

    @Test void aListenerThatFailsWithAnErrorDoesNotLeaveConnectionsCounted() throws Exception {
        HttpServer s = start(x -> x.response().text("ok"), b -> b.listener(new ServerListener() {
            @Override public void connectionClosed(SocketAddress r) { throw new NoClassDefFoundError("a test"); }
        }));
        for (int i = 0; i < 3; i++) {
            try (Raw c = new Raw(s.port())) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
        }
        waitFor(() -> s.activeConnections() == 0);
        assertEquals(0, s.activeConnections());
    }

    @Test void aListenerThatThrowsNeverBreaksARequest() throws Exception {
        ServerListener bad = new ServerListener() {
            @Override public void connectionOpened(SocketAddress r) { throw new IllegalStateException("observer bug"); }
            @Override public void requestCompleted(Request r, int status, long nanos) { throw new IllegalStateException("observer bug"); }
        };
        HttpServer s = start(x -> x.response().text("fine"), b -> b.listener(bad));
        try (Raw c = new Raw(s.port())) {
            assertEquals("fine", c.send(Raw.get("/")).read().text());
            assertEquals("fine", c.send(Raw.get("/")).read().text());
        }
    }
}
