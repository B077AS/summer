package io.github.b077as.summer.client;

import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.PlaintextPolicy;
import io.github.b077as.summer.http.ServerConfig;
import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.http.TlsConfig;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.JsonCodec;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** Every transport against Summer's own server: the same calls, the same promises. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class HttpTest {
    record Note(String text) { }

    private HttpServer plain;
    private HttpServer secure;
    private HttpServer mutual;
    private KeyStore keys;

    private static final AtomicInteger BUSY = new AtomicInteger();

    private static final byte[] PACKED = gzip("x".repeat(1000));

    private static byte[] gzip(String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream packing = new GZIPOutputStream(out)) {
            packing.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static final Handler APP = x -> {
        var response = x.response();
        switch (x.request().rawPath()) {
            case "/echo", "/echo/%E2%80%BFadmin=true" -> response.header("x-seen", x.request().method() + " " + x.request().target() + " "
                            + x.request().headers().first("x-token"))
                    .contentType("application/json").body(x.request().body());
            case "/moved" -> response.status(Status.FOUND).header("location", "/echo");
            case "/busy" -> {
                BUSY.incrementAndGet();
                response.status(Status.SERVICE_UNAVAILABLE).header("retry-after", "0").text("later");
            }
            case "/big" -> response.body(new byte[100_000]);
            case "/packed" -> response.header("content-encoding", "gzip").body(PACKED);
            case "/later" -> {
                Thread.sleep(500);
                response.text("done");
            }
            case "/slow" -> response.stream(out -> {
                out.write('a');
                out.flush();
                try {
                    Thread.sleep(3_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            default -> response.status(404).text("no");
        }
    };

    static Stream<Transport.Factory> transports() {
        return Stream.of(JdkTransport::new, new OkHttpTransport(), new ApacheTransport());
    }

    @BeforeAll
    void start(@TempDir Path temp) throws Exception {
        Path store = temp.resolve("k.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process made = new ProcessBuilder(keytool, "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "2", "-keystore", store.toString(),
                "-storetype", "PKCS12", "-storepass", "changeit").inheritIO().start();
        assertEquals(0, made.waitFor());
        keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(store)) {
            keys.load(in, "changeit".toCharArray());
        }
        plain = server(ServerConfig.builder());
        secure = server(ServerConfig.builder().tls(TlsConfig.builder().keyStore(store, "changeit").build())
                .plaintext(PlaintextPolicy.REJECT));
        mutual = server(ServerConfig.builder().tls(TlsConfig.builder().keyStore(store, "changeit")
                .trustStore(store, "changeit").clientAuth(TlsConfig.ClientAuth.NEED).build()));
    }

    private static HttpServer server(ServerConfig.Builder b) throws IOException {
        return HttpServer.start(b.host("127.0.0.1").port(0).shutdownGrace(Duration.ofMillis(200)).build(), APP);
    }

    @AfterAll
    void stop() {
        List.of(plain, secure, mutual).forEach(HttpServer::close);
    }

    private Http.Builder to(HttpServer s, Transport.Factory transport) {
        String scheme = s == plain ? "http" : "https";
        Http.Builder b = Http.to(scheme + "://localhost:" + s.port()).transport(transport);
        return s == plain ? b : b.trust(keys);
    }

    @ParameterizedTest
    @MethodSource("transports")
    void sendsWhatWasBuiltAndReadsTheAnswer(Transport.Factory transport) {
        try (Http http = to(plain, transport).header("x-token", "abc").build()) {
            Reply reply = http.post("/echo").query("q", "a b&c").json(new Note("hi")).send();
            assertEquals(200, reply.status());
            assertEquals(new Note("hi"), reply.json(Note.class));
            assertEquals("POST /echo?q=a+b%26c abc", reply.headers().first("x-seen"));
            assertEquals("DELETE /echo abc", http.delete("/echo").send().headers().first("x-seen"));
            Reply missing = http.get("/nothing").send();
            assertEquals(404, missing.status());
            assertEquals(404, assertThrows(Reply.Failed.class, () -> missing.json(Note.class)).status());
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void doesNotFollowRedirects(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            assertEquals(302, http.get("/moved").send().status());
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void limitsTheResponseAndTheWholeCall(Transport.Factory transport) {
        try (Http http = to(plain, transport).maxResponseBytes(99_999).build()) {
            assertThrows(UncheckedIOException.class, () -> http.get("/big").send());
            long start = System.nanoTime();
            assertThrows(UncheckedIOException.class, () -> http.get("/slow").timeout(Duration.ofMillis(500)).send());
            assertTrue(System.nanoTime() - start < 2_500_000_000L, "the body counts towards the timeout");
        }
        try (Http http = to(plain, transport).maxResponseBytes(100_000).build()) {
            assertEquals(100_000, http.get("/big").send().body().length);
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void speaksHttp2OverTlsAndHttp11WhenAsked(Transport.Factory transport) {
        try (Http http = to(secure, transport).build()) {
            Reply reply = http.post("/echo").json(new Note("over two")).send();
            assertEquals(Version.HTTP_2, reply.version());
            assertEquals(new Note("over two"), reply.json(Note.class));
        }
        try (Http http = to(secure, transport).version(Version.HTTP_1_1).build()) {
            assertEquals(Version.HTTP_1_1, http.get("/echo").send().version());
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void trustsOnlyWhatItWasToldAndShowsItsIdentity(Transport.Factory transport) {
        try (Http http = Http.to("https://localhost:" + secure.port()).transport(transport).build()) {
            assertThrows(UncheckedIOException.class, () -> http.get("/echo").send(), "a self-signed certificate");
        }
        try (Http http = to(mutual, transport).build()) {
            assertThrows(UncheckedIOException.class, () -> http.get("/echo").send(), "no client certificate");
        }
        try (Http http = to(mutual, transport).identity(keys, "changeit".toCharArray()).build()) {
            assertEquals(200, http.get("/echo").send().status());
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void neitherPathNorHeadersCanReachElsewhere(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            for (String path : new String[] {"//evil.example/x", "@evil.example", "http://evil.example", "/a?b=1", "/a#b"}) {
                assertThrows(IllegalArgumentException.class, () -> http.get(path), path);
            }
            assertThrows(IllegalArgumentException.class, () -> http.get("/echo").header("x", "a\r\nhost: evil"));
            assertThrows(IllegalArgumentException.class, () -> http.get("/echo").header("x y", "a"));
        }
    }

    @ParameterizedTest
    @MethodSource("transports")
    void asksForHttp2WithoutTlsWhereTheLibraryCan(Transport.Factory transport) {
        try (Http http = to(plain, transport).version(Version.HTTP_2).build()) {
            Reply reply = http.get("/echo").send();
            assertEquals(200, reply.status());
            boolean jdk = transport.getClass() != OkHttpTransport.class && transport.getClass() != ApacheTransport.class;
            assertEquals(jdk ? Version.HTTP_1_1 : Version.HTTP_2, reply.version());
        }
    }

    /** A client, a proxy or the server resolves "..", so an id with one in it would leave the path it was put into. */
    @ParameterizedTest
    @MethodSource("transports")
    void aPathStaysWhereItWasPut(Transport.Factory transport) {
        try (Http http = Http.to("http://localhost:" + plain.port() + "/api").transport(transport).build()) {
            for (String path : new String[] {"/a/../../admin", "/..", "/a/.", "/./a", "/a/%2e%2e/admin", "/a/.%2E/admin", "/a/%2e",
                    "/a%2f..%2fadmin", "/a%5C..%5cadmin", "/a/..;x=1/admin"}) {
                assertThrows(IllegalArgumentException.class, () -> http.get(path), path);
            }
            for (String path : new String[] {"/a..b", "/...", "/.well-known/x", "/group%2Fproject", "/a.json"}) {
                assertEquals(404, http.get(path).send().status(), path);
            }
        }
    }

    /** Apache sent what is outside Latin-1 as "?", which started a query. */
    @ParameterizedTest
    @MethodSource("transports")
    void aPathIsSentAsUtf8(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            Reply reply = http.get("/echo/\u203fadmin=true").send();
            assertEquals("GET /echo/%E2%80%BFadmin=true null", reply.headers().first("x-seen"));
        }
    }

    /** Apache keeps five connections to a host unless told otherwise, and the sixth call waited until it timed out. */
    @ParameterizedTest
    @MethodSource("transports")
    void manyCallsAtOnceDoNotWaitForEachOther(Transport.Factory transport) throws Exception {
        try (Http http = to(plain, transport).timeout(Duration.ofMillis(2_500)).build(); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<String>> calls = new ArrayList<>();
            for (int i = 0; i < 40; i++) calls.add(threads.submit(() -> http.get("/later").send().text()));
            for (Future<String> call : calls) assertEquals("done", call.get());
        }
    }

    /** With an application's own codec a route answered 400 to its caller when the service it asked had sent nonsense. */
    @ParameterizedTest
    @MethodSource("transports")
    void aBadAnswerIsNotABadRequest(Transport.Factory transport) {
        JsonCodec strict = new JsonCodec() {
            @Override public byte[] write(Object value) { return new byte[0]; }

            @Override public Object read(byte[] json, Type type) { throw new BadRequest("invalid JSON body"); }
        };
        try (Http http = to(plain, transport).json(strict).build()) {
            Reply reply = http.get("/big").send();
            assertThrows(IllegalStateException.class, () -> reply.json(Note.class));
        }
    }

    /** The JDK's client sent a "?" instead. */
    @ParameterizedTest
    @MethodSource("transports")
    void aHeaderArrivesAsWrittenOrNotAtAll(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            Http.Call call = http.get("/echo").header("x-token", "caf\u00e9");
            if (transport.getClass() == ApacheTransport.class) assertEquals("GET /echo caf\u00e9", call.send().headers().first("x-seen"));
            else assertThrows(IllegalArgumentException.class, call::send);
        }
    }

    /** Whether or not a transport unpacks an answer, its headers say what the body is. */
    @ParameterizedTest
    @MethodSource("transports")
    void theHeadersDescribeTheBody(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            Reply reply = http.get("/packed").send();
            assertArrayEquals(reply.headers().contains("content-encoding") ? PACKED : "x".repeat(1000).getBytes(StandardCharsets.UTF_8), reply.body());
        }
    }

    /** OkHttp repeats a request by itself after 503 with "Retry-After: 0": a payment would be made twice. */
    @ParameterizedTest
    @MethodSource("transports")
    void nothingIsSentTwice(Transport.Factory transport) {
        try (Http http = to(plain, transport).build()) {
            for (Http.Call call : List.of(http.post("/busy").json(new Note("10 euro")), http.post("/busy"), http.delete("/busy"),
                    http.get("/busy"))) {
                int before = BUSY.get();
                Reply reply = call.send();
                assertEquals(503, reply.status());
                assertEquals(List.of("0"), reply.headers().all("retry-after"), "the caller still sees it");
                assertEquals(1, BUSY.get() - before);
            }
        }
    }
}
