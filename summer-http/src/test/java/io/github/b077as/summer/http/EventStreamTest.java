package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.SynchronousQueue;

import static org.junit.jupiter.api.Assertions.*;

/** An event stream that is waiting for something to say must not hold up shutdown, and must end properly. */
class EventStreamTest {
    private static final Handler WAITING = x -> x.response().events(events -> {
        events.send("first");
        new SynchronousQueue<String>().take();            // nothing will ever come
    });

    private static ServerConfig.Builder config() {
        return ServerConfig.builder().host("127.0.0.1").port(0).shutdownGrace(Duration.ofSeconds(20));
    }

    private static void closesQuickly(HttpServer server) {
        long start = System.nanoTime();
        server.close();
        assertTrue(System.nanoTime() - start < 5_000_000_000L, "shutdown waited for the stream");
    }

    @Test void shutdownEndsAStreamOverPlaintext() throws Exception {
        HttpServer server = HttpServer.start(config().build(), WAITING);
        try (Raw c = new Raw(server.port())) {
            c.send(Raw.get("/"));
            var in = new BufferedReader(new InputStreamReader(c.stream(), StandardCharsets.UTF_8));
            for (String line = in.readLine(); !"data: first".equals(line); line = in.readLine()) assertNotNull(line);
            closesQuickly(server);
            String last = null;
            for (String line = in.readLine(); line != null; line = in.readLine()) if (!line.isEmpty()) last = line;
            assertEquals("0", last, "the chunked body is finished, not cut off");
        }
    }

    @Test void aStreamInterruptedWhileItsClientDoesNotReadWaitsWithoutSpinning() throws Exception {
        HttpServer server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).shutdownGrace(Duration.ofSeconds(2)).build(),
                x -> x.response().events(events -> { while (true) events.send("x".repeat(100_000)); }));
        try (Raw c = new Raw(server.port())) {
            c.send(Raw.get("/"));
            Thread.sleep(500);
            Thread closing = Thread.ofPlatform().start(server::close);
            Thread.sleep(200);
            long quietest = Long.MAX_VALUE;             // compiling and collecting garbage take CPU now and then, spinning all the time
            for (int i = 0; i < 4; i++) {
                Duration before = ProcessHandle.current().info().totalCpuDuration().orElseThrow();
                Thread.sleep(400);
                quietest = Math.min(quietest, ProcessHandle.current().info().totalCpuDuration().orElseThrow().minus(before).toMillis());
            }
            assertTrue(closing.isAlive(), "the stream was still waiting");
            closing.join();
            assertTrue(quietest < 200, "400 ms of waiting took " + quietest + " ms of CPU");
        }
    }

    @Test void shutdownEndsAStreamOverTlsAndHttp2(@TempDir Path dir) throws Exception {
        TestCerts certs = TestCerts.create(dir);
        certs.writePem("server", "server.pem", "server-key.pem");
        for (HttpClient.Version version : HttpClient.Version.values()) {
            if (version != HttpClient.Version.HTTP_1_1 && version != HttpClient.Version.HTTP_2) continue;
            TlsConfig tls = TlsConfig.builder().pem(dir.resolve("server.pem"), dir.resolve("server-key.pem")).build();
            HttpServer server = HttpServer.start(config().tls(tls).build(), WAITING);
            try (HttpClient client = HttpClient.newBuilder().sslContext(certs.client(null)).version(version).build()) {
                HttpResponse<java.util.stream.Stream<String>> response = client.send(
                        HttpRequest.newBuilder(URI.create("https://localhost:" + server.port() + "/")).build(),
                        HttpResponse.BodyHandlers.ofLines());
                assertEquals(version, response.version());
                var lines = response.body().iterator();
                assertEquals("data: first", lines.next());
                closesQuickly(server);
                while (lines.hasNext()) assertEquals("", lines.next(), "the response ends without an error");
            }
        }
    }
}
