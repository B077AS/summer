package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket.Listener;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSocketTest {
    @TempDir static Path dir;
    private static TestCerts certs;
    private final List<HttpServer> servers = new ArrayList<>();
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();

    @BeforeAll static void setUp() throws Exception { certs = TestCerts.create(dir); }

    @AfterEach void stop() { servers.forEach(HttpServer::close); }

    private final SocketHandler echo = new SocketHandler() {
        @Override public void message(WebSocket socket, String text) throws IOException {
            if (text.equals("flood")) {
                byte[] big = new byte[512 * 1024];
                try {
                    for (int i = 0; i < 200; i++) socket.send(big);
                    events.add("never disconnected");
                } catch (IOException e) {
                    events.add("disconnected");
                }
            } else if (text.equals("bye")) {
                socket.close(3000, "as you wish");
            } else {
                socket.send(text);
            }
        }

        @Override public void message(WebSocket socket, byte[] binary) throws IOException { socket.send(binary); }

        @Override public void closed(WebSocket socket, int code, String reason) { events.add("closed " + code + " " + reason); }

        @Override public List<String> protocols() { return List.of("v2", "v1"); }

        @Override public boolean compression() { return true; }
    };

    private HttpServer start(ServerConfig.Builder b) throws IOException {
        HttpServer s = HttpServer.start(b.port(0).host("127.0.0.1").shutdownGrace(Duration.ofSeconds(3)).build(), x -> {
            if (x.request().rawPath().equals("/ws")) x.response().webSocket(echo);
            else x.response().text("http");
        });
        servers.add(s);
        return s;
    }

    private static String upgrade(String... extra) {
        return "GET /ws HTTP/1.1\r\nHost: t\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n" + String.join("", extra) + "\r\n";
    }

    private static byte[] masked(int first, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(first);
        if (payload.length < 126) {
            out.write(0x80 | payload.length);
        } else {
            out.write(0x80 | 126);
            out.write(payload.length >> 8);
            out.write(payload.length & 0xff);
        }
        byte[] mask = {1, 2, 3, 4};
        out.writeBytes(mask);
        for (int i = 0; i < payload.length; i++) out.write(payload[i] ^ mask[i & 3]);
        return out.toByteArray();
    }

    /** A raw socket that has upgraded; reads the head and returns it. */
    private static String open(Raw c, String... extra) throws IOException {
        c.send(upgrade(extra));
        return c.readHead().headers().toString();
    }

    private static int closeCode(InputStream in) throws IOException {
        while (true) {
            int first = in.read();
            int length = in.read();
            if (first < 0) return -1;
            byte[] payload = in.readNBytes(length);
            if (first == 0x88) return (payload[0] & 0xff) << 8 | payload[1] & 0xff;
        }
    }

    @Test void theHandshake() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Raw c = new Raw(s.port())) {
            String head = open(c, "Sec-WebSocket-Protocol: v1, v2\r\n", "Origin: http://t\r\n");
            assertTrue(head.contains("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), head);
            assertTrue(head.contains("v2"), head);
        }
        record Refused(int status, String request) { }
        for (Refused r : new Refused[] {
                new Refused(403, upgrade("Origin: http://evil.example\r\n")),
                new Refused(403, upgrade("Origin: null\r\n")),
                new Refused(426, "GET /ws HTTP/1.1\r\nHost: t\r\n\r\n"),
                new Refused(426, upgrade().replace("Version: 13", "Version: 8")),
                new Refused(400, upgrade().replace("dGhlIHNhbXBsZSBub25jZQ==", "short")),
        }) {
            try (Raw c = new Raw(s.port())) {
                assertEquals(r.status(), c.send(r.request()).read().status(), r.request());
            }
        }
    }

    @Test void theJdkClientTalksOverPlaintextAndTls() throws Exception {
        for (boolean secure : new boolean[] {false, true}) {
            ServerConfig.Builder b = ServerConfig.builder();
            if (secure) b.tls(certs.serverKeystore("server").build());
            HttpServer s = start(b);
            BlockingQueue<String> got = new LinkedBlockingQueue<>();
            var client = HttpClient.newBuilder().sslContext(certs.client(null)).build();
            java.net.http.WebSocket ws = client.newWebSocketBuilder().buildAsync(
                    URI.create((secure ? "wss://localhost:" : "ws://localhost:") + s.port() + "/ws"), new Listener() {
                        private final StringBuilder text = new StringBuilder();

                        @Override public CompletionStage<?> onText(java.net.http.WebSocket w, CharSequence data, boolean last) {
                            text.append(data);
                            if (last) {
                                got.add(text.toString());
                                text.setLength(0);
                            }
                            w.request(1);
                            return null;
                        }
                    }).get(10, TimeUnit.SECONDS);
            String long1 = "héllo ".repeat(20_000);
            ws.sendText("hi", true).join();
            ws.sendText(long1, true).join();
            assertEquals("hi", got.poll(10, TimeUnit.SECONDS));
            assertEquals(long1, got.poll(10, TimeUnit.SECONDS));
            ws.sendText("bye", true).join();
            assertEquals("closed 3000 ", events.poll(10, TimeUnit.SECONDS));
        }
    }

    @Test void violationsAreClosedWithTheirCode() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxMessageBytes(1000));
        record Bad(int code, byte[] frames) { }
        for (Bad bad : new Bad[] {
                new Bad(1002, new byte[] {(byte) 0x81, 1, 'a'}),                       // not masked
                new Bad(1002, masked(0x83, new byte[0])),                              // unknown opcode
                new Bad(1002, masked(0x09, new byte[0])),                              // fragmented ping
                new Bad(1002, masked(0x80, new byte[0])),                              // nothing to continue
                new Bad(1007, masked(0x01, new byte[] {(byte) 0xff})),                 // bad UTF-8, first fragment
                new Bad(1009, masked(0x81, new byte[1001])),
                new Bad(1002, masked(0x88, new byte[] {3, (byte) 0xed})),              // close code 1005 on the wire
        }) {
            try (Raw c = new Raw(s.port())) {
                open(c);
                c.send(bad.frames());
                assertEquals(bad.code(), closeCode(c.stream()), java.util.HexFormat.of().formatHex(bad.frames()));
            }
        }
    }

    @Test void aCompressionBombStopsAtTheMessageLimit() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxMessageBytes(10_000));
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(9, true);
        deflater.setInput(new byte[5_000_000]);
        byte[] out = new byte[60_000];
        int n = deflater.deflate(out, 0, out.length, java.util.zip.Deflater.SYNC_FLUSH);
        try (Raw c = new Raw(s.port())) {
            open(c, "Sec-WebSocket-Extensions: permessage-deflate\r\n");
            c.send(masked(0xc2, java.util.Arrays.copyOf(out, n - 4)));
            assertEquals(1009, closeCode(c.stream()));
        }
    }

    /** A socket's own limit replaces the server's in both directions, also for what a compressed message grows to. */
    @Test void aSocketCanHaveItsOwnMessageLimit() throws Exception {
        class Sized implements SocketHandler {
            private final int limit;

            Sized(int limit) { this.limit = limit; }

            @Override public int maxMessageBytes() { return limit; }

            @Override public boolean compression() { return true; }

            @Override public void message(WebSocket socket, byte[] binary) throws IOException { socket.close(3000, ""); }
        }
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").maxMessageBytes(1000).build(),
                x -> x.response().webSocket(new Sized(Integer.parseInt(x.request().headers().first("X-Limit")))));
        servers.add(s);
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(9, true);
        deflater.setInput(new byte[30_000]);
        byte[] small = new byte[2000];
        int n = deflater.deflate(small, 0, small.length, java.util.zip.Deflater.SYNC_FLUSH);
        byte[] bomb = masked(0xc2, java.util.Arrays.copyOf(small, n - 4));
        record Case(int limit, byte[] frames, int code) { }
        for (Case one : new Case[] {
                new Case(0, masked(0x82, new byte[1000]), 3000), new Case(0, masked(0x82, new byte[1001]), 1009),
                new Case(200, masked(0x82, new byte[200]), 3000), new Case(200, masked(0x82, new byte[201]), 1009),
                new Case(20_000, masked(0x82, new byte[20_000]), 3000), new Case(20_000, masked(0x82, new byte[20_001]), 1009),
                new Case(20_000, bomb, 1009), new Case(30_000, bomb, 3000)}) {
            try (Raw c = new Raw(s.port())) {
                open(c, "X-Limit: " + one.limit() + "\r\n", "Sec-WebSocket-Extensions: permessage-deflate\r\n");
                c.send(one.frames());
                assertEquals(one.code(), closeCode(c.stream()), one.limit() + " bytes, " + one.frames().length + " sent");
            }
        }
        for (int wrong : new int[] {-1, 124, (1 << 28) + 1}) {
            try (Raw c = new Raw(s.port())) {
                c.send(upgrade("X-Limit: " + wrong + "\r\n"));
                assertEquals(500, c.readHead().status(), "limit " + wrong);
            }
        }
    }

    @Test void aClientThatDoesNotReadIsDisconnected() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Raw c = new Raw(s.port())) {
            open(c);
            c.send(masked(0x81, "flood".getBytes()));
            assertEquals("disconnected", events.poll(10, TimeUnit.SECONDS));
        }
    }

    /** close() gave a client two seconds for everything that was still on its way. */
    @Test void whatWasSentBeforeTheCloseArrives() throws Exception {
        byte[] big = new byte[32 << 20];
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").build(), x -> x.response().webSocket(new SocketHandler() {
            @Override public void open(WebSocket socket) throws IOException {
                socket.send(big);
                socket.close(3000, "");
            }
        }));
        servers.add(s);
        try (Raw c = new Raw(s.port())) {
            open(c);
            Thread.sleep(3_000);
            assertEquals(10 + big.length, c.stream().readNBytes(10 + big.length).length);
            assertEquals(3000, closeCode(c.stream()));
            assertEquals(-1, c.stream().read(), "and then two seconds for the answer");
        }
    }

    @Test void oddExtensionsAreJustNotAgreedTo() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        for (String offer : new String[] {";", ",", "", ";,;", "permessage-deflate; server_max_window_bits=10", "x; y=;"}) {
            try (Raw c = new Raw(s.port())) {
                Raw.Resp head = c.send(upgrade("Sec-WebSocket-Extensions: " + offer + "\r\n")).readHead();
                assertEquals(101, head.status(), offer);
                assertEquals(null, head.header("sec-websocket-extensions"), offer);
            }
        }
    }

    @Test void silentClientsArePingedThenDropped() throws Exception {
        HttpServer s = start(ServerConfig.builder().idleTimeout(Duration.ofSeconds(1)));
        try (Raw c = new Raw(s.port())) {
            open(c);
            assertArrayEquals(new byte[] {(byte) 0x89, 0}, c.stream().readNBytes(2));
            assertEquals(-1, c.stream().read());
        }
        assertEquals("closed 1006 ", events.poll(5, TimeUnit.SECONDS));
    }

    /** Both directions busy at once. On Windows this stalls within tens of rounds without {@link LostWakeups}. */
    @Test void largeMessagesBothWaysAtOnce() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxMessageBytes(2 << 20).maxUnsentBytes(64 << 20));
        byte[] payload = new byte[1 << 20];
        byte[] frame = new byte[14 + payload.length];
        frame[0] = (byte) 0x82;
        frame[1] = (byte) 0xff;
        frame[7] = 0x10;                                   // 1 MiB, masked with zeros
        for (int round = 0; round < 150; round++) {
            try (Raw c = new Raw(s.port())) {
                c.socket.setSoTimeout(5_000);
                open(c);
                Thread sending = Thread.ofPlatform().start(() -> {
                    try {
                        for (int i = 0; i < 3; i++) c.send(frame);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                assertEquals(3 * (10 + payload.length), c.stream().readNBytes(3 * (10 + payload.length)).length, "round " + round);
                sending.join(5_000);
            }
        }
    }

    @Test void shutdownSaysGoodbye() throws Exception {
        HttpServer s = start(ServerConfig.builder());
        try (Raw c = new Raw(s.port())) {
            open(c);
            Thread closer = Thread.ofPlatform().start(s::close);
            assertEquals(1001, closeCode(c.stream()));
            c.send(masked(0x88, new byte[] {3, (byte) 0xe9}));
            closer.join(5_000);
        }
        assertEquals(0, s.activeConnections());
    }
}
