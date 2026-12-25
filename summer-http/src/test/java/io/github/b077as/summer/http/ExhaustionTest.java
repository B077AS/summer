package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What clients can make the server hold, and that an error in one of its threads is not the end of it. */
class ExhaustionTest {
    private static final int MB = 1024 * 1024;
    private final CountDownLatch release = new CountDownLatch(1);
    private HttpServer server;

    private HttpServer start(ServerConfig.Builder b) throws IOException {
        server = HttpServer.start(b.host("127.0.0.1").port(0).shutdownGrace(Duration.ofMillis(500)).build(), x -> {
            switch (x.request().rawPath()) {
                case "/slow" -> {
                    release.await(20, TimeUnit.SECONDS);
                    x.response().text("slow");
                }
                case "/stream" -> x.response().stream(out -> {
                    out.write("a".repeat(20_000).getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    try {
                        release.await(20, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                    out.write("b".repeat(20_000).getBytes(StandardCharsets.US_ASCII));
                });
                default -> x.response().text("ok " + x.request().body().length);
            }
        });
        return server;
    }

    @AfterEach void stop() {
        release.countDown();
        if (server != null) server.close();
    }

    private static String post(int length) { return "POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: " + length + "\r\n\r\n"; }

    private static void eventually(String what, java.util.function.BooleanSupplier check) throws InterruptedException {
        for (int i = 0; i < 100 && !check.getAsBoolean(); i++) Thread.sleep(50);
        assertTrue(check.getAsBoolean(), what);
    }

    @Test void unfinishedUploadsHaveALimitTogether() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxBufferedBytes(6 * MB));
        List<Raw> clients = new ArrayList<>();
        int refused = 0;
        try {
            for (int i = 0; i < 20; i++) {
                Raw c = new Raw(s.port());
                clients.add(c);
                try {
                    c.send(post(MB)).send(new byte[MB - 1]);
                } catch (SocketException closedOnUs) {
                    refused++;
                }
                assertTrue(s.memory.used() <= 6 * MB, "holds " + s.memory.used());
            }
            eventually("some are refused", () -> s.rejectedRequests() >= 10);
            try (Raw c = new Raw(s.port())) {
                assertEquals(200, c.send("GET / HTTP/1.1\r\nHost: t\r\n\r\n").read().status(), "a request without a body needs none of it");
            }
            assertTrue(refused <= 20);
        } finally {
            for (Raw c : clients) c.close();
        }
        eventually("all is given back: " + s.memory.used(), () -> s.memory.used() == 0);
        try (Raw c = new Raw(s.port())) {
            for (int i = 0; i < 20; i++) assertEquals("ok " + MB, c.send(post(MB)).send(new byte[MB]).read().text());
        }
        eventually("and after requests that were answered", () -> s.memory.used() == 0);
    }

    /** 65 sockets with a message each that never ended filled a heap of 64 MB. */
    @Test void unfinishedMessagesHaveALimitTogether() throws Exception {
        HttpServer s = server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).maxBufferedBytes(6 * MB).build(),
                x -> x.response().webSocket(new SocketHandler() {
                    @Override public void message(WebSocket socket, byte[] binary) throws IOException { socket.send("" + binary.length); }
                    @Override public boolean compression() { return true; }
                }));
        String upgrade = "GET /ws HTTP/1.1\r\nHost: t\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Extensions: permessage-deflate\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n";
        byte[] head = {(byte) 0x82, (byte) 0xff, 0, 0, 0, 0, 0, 0x10, 0, 0, 0, 0, 0, 0};      // 1 MiB, masked with zeros
        List<Raw> clients = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                Raw c = new Raw(s.port());
                clients.add(c);
                assertEquals(101, c.send(upgrade).readHead().status());
                try {
                    c.send(head).send(new byte[MB - 1]);
                } catch (IOException closedOnUs) {
                    // counted below
                }
                assertTrue(s.memory.used() <= 6 * MB, "holds " + s.memory.used());
            }
            eventually("only what fits stays open", () -> s.activeConnections() <= 6);
            assertTrue(s.activeConnections() >= 1);
        } finally {
            for (Raw c : clients) c.close();
        }
        eventually("all is given back", () -> s.memory.used() == 0);
        try (Raw c = new Raw(s.port())) {
            c.send(upgrade).readHead();
            for (int i = 0; i < 20; i++) {
                c.send(head).send(new byte[MB]);
                assertArrayEquals(new byte[] {(byte) 0x81, 7, '1', '0', '4', '8', '5', '7', '6'}, c.stream().readNBytes(9));
            }
            var deflater = new java.util.zip.Deflater(9, true);
            byte[] small = new byte[4096];
            deflater.setInput(new byte[MB]);
            int n = deflater.deflate(small, 0, small.length, java.util.zip.Deflater.SYNC_FLUSH) - 4;
            deflater.end();
            for (int i = 0; i < 20; i++) {
                c.send(new byte[] {(byte) 0xc2, (byte) 0xfe, (byte) (n >> 8), (byte) n, 0, 0, 0, 0}).send(java.util.Arrays.copyOf(small, n));
                assertArrayEquals(new byte[] {(byte) 0x81, 7, '1', '0', '4', '8', '5', '7', '6'}, c.stream().readNBytes(9));
            }
            eventually("a quiet socket holds little: " + s.memory.used(), () -> s.memory.used() <= 8 * 1024);
        }
        eventually("and all is given back again", () -> s.memory.used() == 0);
    }

    @Test void whatWaitsBehindASlowRequestIsNotReadWithoutEnd() throws Exception {
        HttpServer s = start(ServerConfig.builder().bodyTimeout(Duration.ofSeconds(1)));
        try (Raw c = new Raw(s.port())) {
            c.send("GET /slow HTTP/1.1\r\nHost: t\r\n\r\n");
            var sending = CompletableFuture.runAsync(() -> {
                try {
                    for (int i = 0; i < 14; i++) c.send(post(MB)).send(new byte[MB]);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            Thread.sleep(2_500);
            assertTrue(s.memory.used() <= 3 * MB, "holds " + s.memory.used());
            assertEquals(0, s.timeouts(), "it was us who stopped reading");
            release.countDown();
            assertEquals("slow", c.read().text());
            for (int i = 0; i < 14; i++) assertEquals("ok " + MB, c.read().text(), "request " + i);
            sending.get(5, TimeUnit.SECONDS);
        }
        eventually("given back", () -> s.memory.used() == 0);
    }

    @Test void theHeadsOfWaitingRequestsCountToo() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxBufferedBytes(3 * MB));
        String get = "GET /slow HTTP/1.1\r\nHost: t\r\nX: " + "a".repeat(15_000) + "\r\n\r\n";
        List<Raw> clients = new ArrayList<>();
        try {
            for (int i = 0; i < 30; i++) {
                Raw c = new Raw(s.port());
                clients.add(c);
                for (int k = 0; k < 12; k++) c.send(get);
            }
            eventually("more than fits is refused", () -> s.rejectedRequests() > 0);
            assertTrue(s.memory.used() <= 3 * MB, "holds " + s.memory.used());
            release.countDown();
            assertEquals("slow", clients.getFirst().read().text());
        } finally {
            for (Raw c : clients) c.close();
        }
        eventually("all is given back: " + s.memory.used(), () -> s.memory.used() == 0);
    }

    @Test void halfARequestBehindASlowOneTimesOutInItsTurn() throws Exception {
        HttpServer s = start(ServerConfig.builder().bodyTimeout(Duration.ofMillis(300)));
        try (Raw c = new Raw(s.port())) {
            c.send("GET /slow HTTP/1.1\r\nHost: t\r\n\r\n" + post(100) + "half");
            eventually("timed out", () -> s.timeouts() == 1);
            release.countDown();
            assertEquals("slow", c.read().text());
            assertEquals(408, c.read().status());
            assertNull(c.read());
        }
    }

    @Test void continueIsNotWrittenIntoAnotherResponse() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Raw c = new Raw(s.port())) {
            c.send("GET /stream HTTP/1.1\r\nHost: t\r\n\r\n");
            Thread.sleep(200);
            c.send("POST /x HTTP/1.1\r\nHost: t\r\nContent-Length: 4\r\nExpect: 100-continue\r\n\r\n");
            Thread.sleep(300);
            release.countDown();
            assertEquals("a".repeat(20_000) + "b".repeat(20_000), c.read().text());
            assertEquals("ok 4", c.send("body").read().text());
        }
    }

    @Test void aLineWithoutAnEndIsRefusedAtTheHeaderLimit() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxHeaderBytes(4096).maxRequestLine(1024).maxBodyBytes(Integer.MAX_VALUE - 16));
        try (Raw c = new Raw(s.port())) {
            c.send("GET /");
            for (int i = 0; i < 5; i++) {
                Thread.sleep(20);
                c.send("a".repeat(1000));
            }
            int status = c.read().status();
            assertTrue(status == 431 || status == 414, "status " + status);
        }
        try (Raw c = new Raw(s.port())) {                    // the sum of the limits once overflowed, and this was cut off
            c.send("GET / HTTP/1.1\r\nHo");
            Thread.sleep(50);
            assertEquals(200, c.send("st: t\r\n\r\n").read().status());
        }
    }

    @Test void anErrorCostsAConnectionNotTheServer() throws Exception {
        var failing = new AtomicBoolean(true);
        HttpServer s = start(ServerConfig.builder().loops(1).headerTimeout(Duration.ofMillis(200)).listener(new ServerListener() {
            @Override public void connectionOpened(SocketAddress remote) { if (failing.get()) throw new OutOfMemoryError("a test"); }
            @Override public void requestRejected(SocketAddress remote, int status, String reason) { throw new OutOfMemoryError("a test"); }
            @Override public void timedOut(SocketAddress remote, String phase) { throw new OutOfMemoryError("a test"); }
        }));
        for (int i = 0; i < 5; i++) {
            try (Raw c = new Raw(s.port())) {
                assertThrows(IOException.class, () -> {
                    if (c.send("GET / HTTP/1.1\r\nHost: t\r\n\r\n").read() == null) throw new IOException("closed");
                });
            }
        }
        failing.set(false);
        try (Raw c = new Raw(s.port())) {
            assertFalse(gives200(c.send("nonsense\r\n\r\n")));
        }
        try (Raw c = new Raw(s.port())) {
            c.send("GET / HT");
            Thread.sleep(1_500);                             // the sweep that times it out fails too
        }
        try (Raw c = new Raw(s.port())) {
            assertTrue(gives200(c.send("GET / HTTP/1.1\r\nHost: t\r\n\r\n")));
        }
        eventually("every connection is counted off once: " + s.activeConnections(), () -> s.activeConnections() == 0);
    }

    private static boolean gives200(Raw c) {
        try {
            Raw.Resp r = c.read();
            return r != null && r.status() == 200;
        } catch (SocketTimeoutException e) {
            throw new AssertionError("the loop is gone", e);
        } catch (IOException e) {
            return false;
        }
    }

    @Test void noWayRoundTheCheckOfResponseHeaders() {
        Response r = new Response();
        for (String bad : new String[] {"a\r\nSet-Cookie: sid=evil", "a\nb", "a\u010d\u010ab", "a\0b"}) {
            assertThrows(IllegalArgumentException.class, () -> r.headers().set("X-Name", bad));
            assertThrows(IllegalArgumentException.class, () -> r.headers().add("X-Name", bad));
            assertThrows(IllegalArgumentException.class, () -> r.headers().add(bad, "x"));
        }
        assertThrows(IllegalArgumentException.class, () -> r.headers().set("Content-Length", "5"));
        assertEquals(0, r.headers().size());
    }

    @Test void anAddressIsNeverLookedUp() {
        for (String odd : new String[] {".a:b", ".:", ".1:2", "a.b:c", ":::", "1:2"}) assertNull(IpLiteral.parse(odd), odd);
    }

    @Test void aRequestInALogShowsNoQuery() {
        var seen = new String[1];
        InProcess.get("/reset?token=secret").send(x -> seen[0] = x.request().toString());
        assertEquals("GET /reset", seen[0]);
    }
}
