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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A library in place of our HTTP/2 ({@link NettyHttp2}), and the checks the engine keeps making when one is. */
class ProtocolTest {
    @TempDir static Path dir;
    private static TestCerts certs;
    private static Path file;
    private static final byte[] BIG = new byte[300_000];
    private final List<HttpServer> servers = new ArrayList<>();

    @BeforeAll static void setUp() throws Exception {
        certs = TestCerts.create(dir);
        for (int i = 0; i < BIG.length; i++) BIG[i] = (byte) (i * 31);
        file = Files.write(dir.resolve("big.bin"), BIG);
    }

    @AfterEach void stop() {
        servers.forEach(HttpServer::close);
    }

    private final Handler handler = x -> {
        Request r = x.request();
        Response res = x.response();
        switch (r.rawPath()) {
            case "/echo" -> res.body(r.body());
            case "/stream" -> res.stream(out -> out.write(BIG));
            case "/file" -> res.file(file);
            case "/empty" -> res.status(204);
            default -> res.text(r.protocol() + " " + r.method() + " " + r.target() + " " + r.headers().first("host"));
        }
    };

    private HttpServer start(ServerConfig.Builder b) throws IOException {
        HttpServer s = HttpServer.start(b.port(0).host("127.0.0.1").shutdownGrace(Duration.ofSeconds(1)).build(), handler);
        servers.add(s);
        return s;
    }

    @Test void aLibraryServesHttp2InOurPlace() throws Exception {
        HttpServer s = start(ServerConfig.builder().tls(certs.serverKeystore("server").build()).http2(new NettyHttp2()));
        try (HttpClient client = HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_2).build()) {
            HttpResponse<String> hello = client.send(to(s, "/hello?a=1").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(HttpClient.Version.HTTP_2, hello.version());
            assertEquals("HTTP/2 GET /hello?a=1 localhost:" + s.port(), hello.body());

            var echo = to(s, "/echo").POST(HttpRequest.BodyPublishers.ofByteArray(BIG)).build();
            assertArrayEquals(BIG, client.send(echo, HttpResponse.BodyHandlers.ofByteArray()).body());
            for (String path : List.of("/stream", "/file")) {
                assertArrayEquals(BIG, client.send(to(s, path).build(), HttpResponse.BodyHandlers.ofByteArray()).body(), path);
            }
            assertEquals(204, client.send(to(s, "/empty").build(), HttpResponse.BodyHandlers.discarding()).statusCode());
        }
    }

    private static HttpRequest.Builder to(HttpServer s, String path) {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + path)).timeout(Duration.ofSeconds(20));
    }

    @Test void thePrefaceWithoutTlsGoesToTheLibraryToo() throws Exception {
        CompletableFuture<byte[]> seen = new CompletableFuture<>();
        Protocol recording = host -> new Protocol.Session() {
            @Override public void run() throws IOException {
                seen.complete(host.in().readNBytes(H2Connection.PREFACE.length));
                host.out().write('!');
            }

            @Override public void abort() {
                host.close();
            }
        };
        HttpServer s = start(ServerConfig.builder().http2(recording));
        try (Socket socket = new Socket("127.0.0.1", s.port())) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(H2Connection.PREFACE);
            InputStream in = socket.getInputStream();
            assertEquals('!', in.read());
        }
        assertArrayEquals(H2Connection.PREFACE, seen.get(10, TimeUnit.SECONDS));
    }

    @Test void theEngineChecksWhatTheLibraryHandsIn() throws Exception {
        HttpServer s = start(ServerConfig.builder().maxBodyBytes(10).maxHeaderCount(3));
        ProtocolHost host = new ProtocolHost(s, ServerConfig.builder().maxBodyBytes(10).maxHeaderCount(3).build(),
                InputStream.nullInputStream(), new ByteArrayOutputStream(), () -> { }, null, null);

        assertEquals("/a", host.request("GET", "/a?b", headers("host", "x"), new byte[0]).rawPath());
        for (Headers bad : List.of(headers(), headers("host", "x", "host", "x"), headers("host", "a b"),
                headers("host", "x", "connection", "close"), headers("host", "x", "transfer-encoding", "chunked"),
                headers("host", "x", "bad name", "v"), headers("host", "x", "a", "v\r\nb: c"), headers("host", "x", "a", " v"),
                headers("host", "x", "content-length", "5"), headers("host", "x", "te", "gzip"),
                headers("host", "x", "a", "1", "b", "2", "c", "3"))) {
            assertThrows(IllegalArgumentException.class, () -> host.request("GET", "/", bad, new byte[0]), bad.toString());
        }
        for (String target : List.of("", "a", "*", "/a b", "/a#b", "/a\\b", "/é")) {
            assertThrows(IllegalArgumentException.class, () -> host.request("GET", target, headers("host", "x"), new byte[0]), target);
        }
        assertThrows(IllegalArgumentException.class, () -> host.request("BREW", "/", headers("host", "x"), new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> host.request("GET", "/", headers("host", "x"), new byte[11]));
    }

    @Test void nothingReachesTheLibraryAfterTheEndOfABody() throws Exception {
        HttpServer s = HttpServer.start(ServerConfig.builder().port(0).host("127.0.0.1").build(), x -> x.response().stream(out -> {
            kept = out;
            out.write('a');
        }));
        servers.add(s);
        ProtocolHost host = new ProtocolHost(s, ServerConfig.builder().build(), InputStream.nullInputStream(), new ByteArrayOutputStream(),
                () -> { }, null, null);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        host.respond(host.request("GET", "/", headers("host", "x"), new byte[0]), new Protocol.Reply() {
            @Override public void head(int status, Headers headers, long length, boolean last) { }
            @Override public OutputStream body() { return sent; }
        });
        assertThrows(IOException.class, () -> kept.write('b'));
        assertThrows(IOException.class, () -> kept.flush());
        assertEquals("a", sent.toString());
    }

    private volatile OutputStream kept;

    private static Headers headers(String... pairs) {
        Headers h = new Headers();
        for (int i = 0; i < pairs.length; i += 2) h.add(pairs[i], pairs[i + 1]);
        return h;
    }
}
