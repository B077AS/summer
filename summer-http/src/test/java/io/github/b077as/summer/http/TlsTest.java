package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TlsTest {
    Path dir;
    TestCerts certs;
    private final List<HttpServer> servers = new ArrayList<>();

    @BeforeAll void certs(@TempDir Path temp) throws Exception {
        dir = temp;
        certs = TestCerts.create(dir);
        certs.writePem("server", "server.pem", "server-key.pem");
        certs.writePem("other", "other.pem", "other-key.pem");
        certs.writePem("wild", "wild.pem", "wild-key.pem");
    }

    @AfterEach void stopAll() { servers.forEach(HttpServer::close); servers.clear(); }

    private HttpServer start(Handler h, TlsConfig tls, Consumer<ServerConfig.Builder> tweak) throws IOException {
        ServerConfig.Builder b = ServerConfig.builder().host("127.0.0.1").port(0).loops(2).shutdownGrace(Duration.ofSeconds(2)).tls(tls);
        tweak.accept(b);
        HttpServer s = HttpServer.start(b.build(), h);
        servers.add(s);
        return s;
    }

    private HttpServer start(Handler h, TlsConfig tls) throws IOException { return start(h, tls, b -> { }); }

    private TlsConfig basic() { return certs.serverKeystore("server").build(); }

    /** Echoes what TLS established for the request. */
    private static final Handler WHO = x -> {
        TlsInfo t = x.request().tls();
        x.response().text(t == null ? "plain" : t.protocol() + "|" + t.applicationProtocol() + "|" + t.serverName() + "|" + t.clientCommonName() + "|" + t.isClientAuthenticated());
    };

    private static final Handler ECHO = x -> x.response().text(x.request().method() + " " + x.request().rawPath() + " body=" + x.request().body().length);

    // ------------------------------------------------------------------ basics

    @Test void tls12IsSpokenToo() throws Exception {
        HttpServer s = start(WHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost", "TLSv1.2")) {
            assertTrue(c.send(Raw.get("/")).read().text().startsWith("TLSv1.2|"));
        }
    }

    /** The JDK's own client will not offer 1.1, so the hello is written by hand. */
    @Test void tls11IsRefused() throws Exception {
        HttpServer s = start(WHO, basic());
        var body = new java.io.ByteArrayOutputStream();
        body.write(new byte[] {3, 2});                                        // "I speak TLS 1.1"
        body.write(new byte[32]);                                             // random
        body.write(new byte[] {0, 0, 4, (byte) 0xc0, 9, (byte) 0xc0, 0x13, 1, 0});        // no session, two suites, no compression
        body.write(new byte[] {0, 14, 0, 10, 0, 4, 0, 2, 0, 23, 0, 11, 0, 2, 1, 0});      // extensions: P-256, uncompressed points
        byte[] hello = body.toByteArray();
        try (java.net.Socket c = new java.net.Socket("127.0.0.1", s.port())) {
            c.setSoTimeout(5000);
            c.getOutputStream().write(new byte[] {22, 3, 2, 0, (byte) (hello.length + 4), 1, 0, 0, (byte) hello.length});
            c.getOutputStream().write(hello);
            byte[] answer = c.getInputStream().readNBytes(7);
            assertTrue(answer.length == 0 || answer[0] == 21, "an alert or nothing, never a server hello: " + java.util.Arrays.toString(answer));
            if (answer.length == 7) assertEquals(70, answer[6], "protocol_version");
        }
    }

    @Test void httpsServesRequestsAndTellsTheHandlerWhatTlsEstablished() throws Exception {
        HttpServer s = start(WHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            Raw.Resp r = c.send(Raw.get("/")).read();
            assertEquals(200, r.status());
            assertEquals("TLSv1.3|null|localhost|null|false", r.text());
            assertEquals(200, c.send(Raw.get("/again")).read().status(), "keep-alive works over TLS");
        }
        assertEquals(1, s.tlsHandshakes());
    }

    @Test void alpnNegotiatesHttp11AndRefusesWhatItDoesNotSpeak() throws Exception {
        HttpServer s = start(WHO, basic(), b -> b.http2(false));
        try (Raw c = Raw.tlsAlpn(s.port(), certs.client(null), "localhost", "h2", "http/1.1")) {
            assertEquals("TLSv1.3|http/1.1|localhost|null|false", c.send(Raw.get("/")).read().text(), "offered h2 and http/1.1: the server picks the one it speaks");
        }
        assertThrows(IOException.class, () -> { try (Raw c = Raw.tlsAlpn(s.port(), certs.client(null), "localhost", "h2")) { c.send(Raw.get("/")).read(); } },
                "a client that speaks only h2 must not be silently served HTTP/1.1");
    }

    @Test void theJdkHttpClientTalksToIt() throws Exception {
        HttpServer s = start(ECHO, basic());
        HttpClient client = HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + "/jdk")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("GET /jdk body=0", r.body());
        HttpResponse<String> p = client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + "/post")).POST(HttpRequest.BodyPublishers.ofString("x".repeat(40_000))).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals("POST /post body=40000", p.body());
        HttpResponse<String> h2 = HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_2).build()
                .send(HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + "/h2pref")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(HttpClient.Version.HTTP_2, h2.version());
        assertEquals("GET /h2pref body=0", h2.body());
    }

    @Test void pipeliningFragmentsAndLargeBodiesBehaveLikePlaintext() throws Exception {
        HttpServer s = start(ECHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            c.send(Raw.get("/1") + Raw.get("/2") + Raw.get("/3"));
            assertEquals("GET /1 body=0", c.read().text());
            assertEquals("GET /2 body=0", c.read().text());
            assertEquals("GET /3 body=0", c.read().text());
            c.drip("POST /slow HTTP/1.1\r\nHost: t\r\nContent-Length: 5\r\n\r\nhello", 0);
            assertEquals("POST /slow body=5", c.read().text());
            c.send("POST /big HTTP/1.1\r\nHost: t\r\nContent-Length: 600000\r\n\r\n").send(new byte[600_000]);
            assertEquals("POST /big body=600000", c.read().text());
            c.send("POST /chunked HTTP/1.1\r\nHost: t\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n");
            assertEquals("POST /chunked body=11", c.read().text());
        }
    }

    @Test void malformedRequestsAreRejectedOverTlsToo() throws Exception {
        HttpServer s = start(ECHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertEquals(400, c.send("GET / HTTP/1.1\nHost: t\n\n").read().status());
            assertTrue(c.drainsToClose());
        }
        assertEquals(1, s.rejectedRequests());
    }

    @Test void streamingFilesAndBackpressureWorkOverTls() throws Exception {
        byte[] file = new byte[2 * 1024 * 1024 + 5];
        for (int i = 0; i < file.length; i++) file[i] = (byte) (i * 11);
        Path f = Files.write(dir.resolve("blob.bin"), file);
        HttpServer s = start(x -> {
            switch (x.request().rawPath()) {
                case "/file" -> x.response().file(f);
                case "/stream" -> x.response().stream(out -> { out.write("one,".getBytes(StandardCharsets.UTF_8)); out.flush(); out.write("two".getBytes(StandardCharsets.UTF_8)); });
                default -> x.response().body(new byte[4 * 1024 * 1024]);
            }
        }, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertArrayEquals(file, c.send(Raw.get("/file")).read().body());
            assertEquals("one,two", c.send(Raw.get("/stream")).read().text());
            c.send(Raw.get("/big"));
            Thread.sleep(300);                                          // slow reader: the server's write must wait, not fail
            assertEquals(4 * 1024 * 1024, c.read().body().length);
            assertEquals(200, c.send("HEAD /file HTTP/1.1\r\nHost: t\r\n\r\n").read(true).status());
        }
    }

    @Test void manyConcurrentTlsClients() throws Exception {
        HttpServer s = start(ECHO, basic());
        SSLContext client = certs.client(null);
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> fs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                int id = i;
                fs.add(ex.submit(() -> {
                    int ok = 0;
                    try (Raw c = Raw.tls(s.port(), client, "localhost")) {
                        for (int j = 0; j < 10; j++) if (c.send(Raw.get("/c" + id + "/" + j)).read().text().equals("GET /c" + id + "/" + j + " body=0")) ok++;
                    }
                    return ok;
                }));
            }
            int total = 0;
            for (Future<Integer> f : fs) total += f.get(60, TimeUnit.SECONDS);
            assertEquals(1000, total);
        }
        assertEquals(100, s.tlsHandshakes());
    }

    // ------------------------------------------------------------------ one port, both protocols

    @Test void plaintextPolicyAllowServesPlainHttpOnTheSamePort() throws Exception {
        HttpServer s = start(WHO, basic(), b -> b.plaintext(PlaintextPolicy.ALLOW));
        try (Raw c = new Raw(s.port())) { assertEquals("plain", c.send(Raw.get("/")).read().text()); }
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) { assertTrue(c.send(Raw.get("/")).read().text().startsWith("TLSv1.3")); }
    }

    @Test void plaintextPolicyRedirectSendsClientsToHttps() throws Exception {
        HttpServer s = start(WHO, basic());                              // REDIRECT is the default
        try (Raw c = new Raw(s.port())) {
            Raw.Resp r = c.send("GET /a/b?x=1 HTTP/1.1\r\nHost: example.com:8443\r\n\r\n").read();
            assertEquals(308, r.status());
            assertEquals("https://example.com:8443/a/b?x=1", r.header("location"));
            assertEquals("no-store", r.header("cache-control"));
        }
        try (Raw c = new Raw(s.port())) {                                // as a proxy asks
            Raw.Resp r = c.send("GET http://example.com/a?x=1 HTTP/1.1\r\nHost: example.com\r\n\r\n").read();
            assertEquals("https://example.com/a?x=1", r.header("location"));
        }
    }

    @Test void aRefusalAfterASocketIsWhatHttp2AnswersToo() throws Exception {
        HttpServer s = start(x -> {
            x.response().webSocket(new SocketHandler() { });
            if (x.request().rawPath().equals("/refused")) x.response().status(403).text("no");
        }, basic());
        try (HttpClient client = HttpClient.newBuilder().sslContext(certs.client(null)).version(HttpClient.Version.HTTP_2).build()) {
            for (String path : new String[] {"/refused", "/socket"}) {
                HttpResponse<String> r = client.send(HttpRequest.newBuilder(URI.create("https://localhost:" + s.port() + path)).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(HttpClient.Version.HTTP_2, r.version());
                assertEquals(path.equals("/refused") ? 403 : 426, r.statusCode());
            }
        }
    }

    @Test void aHandlerThatLeavesItsThreadInterruptedIsAnsweredAllTheSame() throws Exception {
        HttpServer s = start(x -> {
            Thread.currentThread().interrupt();
            x.response().text("x");
        }, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            for (int i = 0; i < 2; i++) assertEquals("x", c.send(Raw.get("/")).read().text());
        }
    }

    @Test void plaintextPolicyRejectAndRedirectWithoutAHost() throws Exception {
        HttpServer reject = start(WHO, basic(), b -> b.plaintext(PlaintextPolicy.REJECT));
        try (Raw c = new Raw(reject.port())) {
            assertEquals(403, c.send(Raw.get("/")).read().status());
            assertTrue(c.drainsToClose());
        }
        HttpServer redirect = start(WHO, basic());
        try (Raw c = new Raw(redirect.port())) {
            assertEquals(403, c.send("GET / HTTP/1.0\r\n\r\n").read().status(), "nothing to redirect to without a Host");
        }
    }

    @Test void withoutTlsConfiguredNothingChanges() throws Exception {
        HttpServer s = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).loops(1).build(), WHO);
        servers.add(s);
        try (Raw c = new Raw(s.port())) { assertEquals("plain", c.send(Raw.get("/")).read().text()); }
        assertFalse(s.reloadTls());
    }

    @Test void junkThatLooksLikeTlsOrLikeNothingIsDroppedWithoutHarm() throws Exception {
        HttpServer s = start(WHO, basic());
        try (Raw c = new Raw(s.port())) { c.send(new byte[]{0x16, 0x03, 0x01, 0x00, 0x05, 1, 2, 3, 4, 5}); assertTrue(c.drainsToClose()); }
        try (Raw c = new Raw(s.port())) { c.send(new byte[]{(byte) 0xff, (byte) 0xfe, 0, 1, 2, 3, '\r', '\n', '\r', '\n'}); assertEquals(400, c.read().status()); }
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
        assertTrue(s.tlsHandshakeFailures() >= 1);
    }

    // ------------------------------------------------------------------ mutual TLS

    private TlsConfig mtls(TlsConfig.ClientAuth auth) { return certs.serverKeystore("server").clientAuth(auth).trustStore(certs.file("server-trust.p12"), TestCerts.PW).build(); }

    @Test void mtlsNeedAcceptsATrustedClientAndExposesItsIdentity() throws Exception {
        HttpServer s = start(WHO, mtls(TlsConfig.ClientAuth.NEED));
        try (Raw c = Raw.tls(s.port(), certs.client("alice"), "localhost")) {
            assertEquals("TLSv1.3|null|localhost|alice|true", c.send(Raw.get("/")).read().text());
        }
    }

    @Test void mtlsNeedRefusesClientsWithoutOrWithAnUntrustedCertificate() throws Exception {
        HttpServer s = start(WHO, mtls(TlsConfig.ClientAuth.NEED));
        assertTrue(failsToTalk(s.port(), certs.client(null)), "no client certificate");
        assertTrue(failsToTalk(s.port(), certs.clientForced("mallory")), "certificate not in the trust store, presented anyway");
        try (Raw polite = Raw.tls(s.port(), certs.client("mallory"), "localhost")) { assertNull(polite.send(Raw.get("/")).read(), "a polite client holding an unaccepted certificate stays anonymous, and NEED refuses anonymous"); } catch (IOException expected) { /* handshake refused: also fine */ }
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (s.tlsHandshakeFailures() < 2 && System.nanoTime() < end) Thread.sleep(20);
        assertTrue(s.tlsHandshakeFailures() >= 2);
        try (Raw c = Raw.tls(s.port(), certs.client("alice"), "localhost")) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
    }

    /** With TLS 1.3 a rejected client certificate may only surface on first use, not at startHandshake: try both. */
    private boolean failsToTalk(int port, SSLContext ctx) {
        try (Raw c = Raw.tls(port, ctx, "localhost")) {
            return c.send(Raw.get("/")).read() == null;
        } catch (IOException e) {
            return true;
        }
    }

    @Test void mtlsWantAllowsAnonymousButStillRefusesBadCertificates() throws Exception {
        HttpServer s = start(WHO, mtls(TlsConfig.ClientAuth.WANT));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) { assertEquals("TLSv1.3|null|localhost|null|false", c.send(Raw.get("/")).read().text()); }
        try (Raw c = Raw.tls(s.port(), certs.client("alice"), "localhost")) { assertTrue(c.send(Raw.get("/")).read().text().endsWith("|alice|true")); }
        assertTrue(failsToTalk(s.port(), certs.clientForced("mallory")), "presenting an untrusted certificate is an error even when optional");
        try (Raw polite = Raw.tls(s.port(), certs.client("mallory"), "localhost")) { assertEquals("TLSv1.3|null|localhost|null|false", polite.send(Raw.get("/")).read().text(), "a polite client simply stays anonymous"); }
    }

    @Test void expiredAndNotYetValidClientCertificatesAreRefusedEvenWhenTheirIssuerIsTrusted() throws Exception {
        TlsConfig cfg = certs.serverKeystore("server").clientAuth(TlsConfig.ClientAuth.NEED).trustStore(certs.file("validity-trust.p12"), TestCerts.PW).build();
        HttpServer s = start(WHO, cfg);
        try (Raw c = Raw.tls(s.port(), certs.client("alice"), "localhost")) { assertTrue(c.send(Raw.get("/")).read().text().endsWith("|alice|true"), "the valid one still works"); }
        assertTrue(failsToTalk(s.port(), certs.clientForced("expired")), "expired");
        assertTrue(failsToTalk(s.port(), certs.clientForced("future")), "not yet valid");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (s.tlsHandshakeFailures() < 2 && System.nanoTime() < end) Thread.sleep(20);
        assertTrue(s.tlsHandshakeFailures() >= 2);
    }

    /** A resumed session shows no certificate, so nobody looked at its dates again: it opened the door for a day more. */
    @Test void aSessionIsNotResumedPastTheEndOfItsCertificate() throws Exception {
        certs.dated("brief", "CN=brief", "-30d+9S");
        certs.trust("brief-trust", "brief");
        long end = ((java.security.cert.X509Certificate) certs.load("brief").getCertificate("brief")).getNotAfter().getTime();
        HttpServer s = start(WHO, certs.serverKeystore("server").clientAuth(TlsConfig.ClientAuth.NEED).trustStore(certs.file("brief-trust.p12"), TestCerts.PW).build());
        var newer = certs.client("brief");
        var older = certs.client("brief");
        for (int i = 0; i < 2; i++) {                       // the second time resumes
            try (Raw c = Raw.tls(s.port(), newer, "localhost", "TLSv1.3")) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
            try (Raw c = Raw.tls(s.port(), older, "localhost", "TLSv1.2")) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
        }
        Thread.sleep(Math.max(0, end + 1_100 - System.currentTimeMillis()));
        assertTrue(failsToTalk(s.port(), newer), "TLS 1.3");
        assertThrows(IOException.class, () -> {
            try (Raw c = Raw.tls(s.port(), older, "localhost", "TLSv1.2")) {
                if (c.send(Raw.get("/")).read() == null) throw new IOException("closed");
            }
        }, "TLS 1.2");
    }

    @Test void trustAnchorsCanBeGivenAsPem() throws Exception {
        TlsConfig cfg = certs.serverKeystore("server").clientAuth(TlsConfig.ClientAuth.NEED).trustPem(certs.file("alice-ca.pem")).build();
        HttpServer s = start(WHO, cfg);
        try (Raw c = Raw.tls(s.port(), certs.client("alice"), "localhost")) { assertTrue(c.send(Raw.get("/")).read().text().endsWith("|alice|true")); }
    }

    // ------------------------------------------------------------------ protocol policy and SNI

    @Test void protocolsCanBeRestricted() throws Exception {
        HttpServer only13 = start(WHO, certs.serverKeystore("server").protocols("TLSv1.3").build());
        try (Raw c = Raw.tls(only13.port(), certs.client(null), "localhost", "TLSv1.3")) { assertEquals(200, c.send(Raw.get("/")).read().status()); }
        assertThrows(IOException.class, () -> Raw.tls(only13.port(), certs.client(null), "localhost", "TLSv1.2").close());
        HttpServer defaults = start(WHO, basic());
        try (Raw c = Raw.tls(defaults.port(), certs.client(null), "localhost", "TLSv1.2")) { assertTrue(c.send(Raw.get("/")).read().text().startsWith("TLSv1.2")); }
    }

    @Test void defaultCipherSuitesAreAuthenticatedEncryptionOnlyAndCanBeWidenedOnPurpose() throws Exception {
        String cbc = "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256", gcm = "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256";
        HttpServer secure = start(WHO, basic());
        assertTrue(handshakeWith(secure.port(), "TLSv1.2", cbc) == null, "a client that only knows CBC is refused by default");
        assertEquals(gcm, handshakeWith(secure.port(), "TLSv1.2", cbc, gcm), "offered both, the server picks the AEAD suite");
        assertNotNull(handshakeWith(secure.port(), "TLSv1.3"), "TLS 1.3 is unaffected");
        HttpServer legacy = start(WHO, certs.serverKeystore("server").cipherSuites(cbc, gcm).build());
        assertEquals(cbc, handshakeWith(legacy.port(), "TLSv1.2", cbc), "widening the list is an explicit decision");
    }

    /** @return the negotiated suite, or null if the handshake was refused */
    private String handshakeWith(int port, String protocol, String... suites) throws Exception {
        try (SSLSocket s = (SSLSocket) certs.client(null).getSocketFactory().createSocket(java.net.InetAddress.getByName("127.0.0.1"), port)) {
            javax.net.ssl.SSLParameters p = s.getSSLParameters();
            p.setProtocols(new String[]{protocol});
            if (suites.length > 0) p.setCipherSuites(suites);
            p.setServerNames(List.of(new javax.net.ssl.SNIHostName("localhost")));
            s.setSSLParameters(p);
            s.setSoTimeout(5000);
            s.startHandshake();
            return s.getSession().getCipherSuite();
        } catch (IOException e) {
            return null;
        }
    }

    @Test void theCertificateFollowsTheSniName() throws Exception {
        TlsConfig cfg = TlsConfig.builder().pem(certs.file("server.pem"), certs.file("server-key.pem")).pem(certs.file("other.pem"), certs.file("other-key.pem"))
                .pem(certs.file("wild.pem"), certs.file("wild-key.pem")).build();
        HttpServer s = start(WHO, cfg);
        assertEquals("CN=localhost", servedSubject(s.port(), "localhost"));
        assertEquals("CN=other.test", servedSubject(s.port(), "other.test"));
        assertEquals("CN=wild.test", servedSubject(s.port(), "a.wild.test"), "wildcard covers one label");
        assertEquals("CN=localhost", servedSubject(s.port(), "unknown.example"), "unknown names get the first (default) certificate");
        assertEquals("CN=localhost", servedSubject(s.port(), "a.b.wild.test"), "a wildcard does not cover two labels");
    }

    /** The JDK asks for a certificate of one kind of key after another, and took the first answer it got. */
    @Test void theCertificateFollowsTheSniNameWhateverItsKindOfKey() throws Exception {
        certs.rsaKeypair("rsa", "CN=rsa.test", "dns:rsa.test");
        TlsConfig.Builder ecFirst = TlsConfig.builder().keyStore(certs.file("server.p12"), TestCerts.PW).keyStore(certs.file("rsa.p12"), TestCerts.PW);
        TlsConfig.Builder rsaFirst = TlsConfig.builder().keyStore(certs.file("rsa.p12"), TestCerts.PW).keyStore(certs.file("server.p12"), TestCerts.PW);
        HttpServer ec = start(WHO, ecFirst.build()), rsa = start(WHO, rsaFirst.build());
        for (String version : new String[] {"TLSv1.3", "TLSv1.2"}) {
            for (HttpServer s : new HttpServer[] {ec, rsa}) {
                assertEquals("CN=rsa.test", servedSubject(s.port(), "rsa.test", version), version);
                assertEquals("CN=localhost", servedSubject(s.port(), "localhost", version), version);
            }
            assertEquals("CN=localhost", servedSubject(ec.port(), "unknown.example", version), "the default is the first");
            assertEquals("CN=rsa.test", servedSubject(rsa.port(), "unknown.example", version), "the default is the first");
            assertEquals("CN=rsa.test", servedSubject(rsa.port(), null, version), "also without a name");
        }
    }

    /** One site with a certificate of each kind: a client that can only use the second still gets it. */
    @Test void aSiteMayHaveACertificateForEachKindOfKey() throws Exception {
        certs.rsaKeypair("server-rsa", "CN=localhost,O=RSA", "dns:localhost,ip:127.0.0.1");
        HttpServer s = start(WHO, TlsConfig.builder().keyStore(certs.file("server-rsa.p12"), TestCerts.PW).keyStore(certs.file("server.p12"), TestCerts.PW).build());
        for (String sni : new String[] {"localhost", null}) {
            for (String suite : new String[] {"TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"}) {
                try (SSLSocket c = (SSLSocket) TestCerts.trustAll().getSocketFactory().createSocket("127.0.0.1", s.port())) {
                    var p = c.getSSLParameters();
                    if (sni != null) p.setServerNames(List.of(new javax.net.ssl.SNIHostName(sni)));
                    p.setProtocols(new String[] {"TLSv1.2"});
                    p.setCipherSuites(new String[] {suite});
                    c.setSSLParameters(p);
                    c.startHandshake();
                    assertEquals(suite, c.getSession().getCipherSuite(), "name " + sni);
                }
            }
        }
    }

    @Test void theDefaultCertificateMayHaveNamesOfAnyKind() throws Exception {
        certs.otherNameKeypair("domain");
        HttpServer s = start(WHO, TlsConfig.builder().keyStore(certs.file("domain.p12"), TestCerts.PW).keyStore(certs.file("other.p12"), TestCerts.PW).build());
        for (String sni : new String[] {null, "localhost", "unknown.test"}) {
            assertTrue(servedSubject(s.port(), sni, "TLSv1.3").contains("O=Domain"), "name " + sni);
        }
    }

    private String servedSubject(int port, String sni, String... protocols) throws Exception {
        try (Raw c = Raw.tls(port, TestCerts.trustAll(), sni, protocols)) {
            return ((java.security.cert.X509Certificate) ((SSLSocket) c.socket).getSession().getPeerCertificates()[0]).getSubjectX500Principal().getName();
        }
    }

    @Test void theSniNameReachesTheHandler() throws Exception {
        TlsConfig cfg = TlsConfig.builder().pem(certs.file("server.pem"), certs.file("server-key.pem")).pem(certs.file("other.pem"), certs.file("other-key.pem")).build();
        HttpServer s = start(WHO, cfg);
        try (Raw c = Raw.tls(s.port(), certs.client(null), "other.test")) {
            assertEquals("TLSv1.3|null|other.test|null|false", c.send("GET / HTTP/1.1\r\nHost: other.test\r\n\r\n").read().text());
        }
    }

    // ------------------------------------------------------------------ hot reload

    @Test void renewedCertificatesAreServedToNewConnectionsOnlyAndABrokenFileKeepsTheOldOne() throws Exception {
        Path cert = dir.resolve("live.pem"), key = dir.resolve("live-key.pem");
        Files.copy(certs.file("server.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(certs.file("server-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
        HttpServer s = start(WHO, TlsConfig.builder().pem(cert, key).reloadInterval(Duration.ZERO).build());
        assertEquals("CN=localhost", servedSubject(s.port(), "localhost"));

        try (Raw oldConnection = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertEquals(200, oldConnection.send(Raw.get("/")).read().status());
            Files.copy(certs.file("other.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
            Files.copy(certs.file("other-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
            Files.setLastModifiedTime(cert, FileTime.fromMillis(System.currentTimeMillis() + 5000));
            assertTrue(s.reloadTls(), "changed files must be picked up");
            assertEquals("CN=other.test", servedSubject(s.port(), "localhost"), "new connections get the new certificate");
            assertEquals(200, oldConnection.send(Raw.get("/")).read().status(), "the connection in flight is untouched");
        }
        Files.writeString(cert, "this is not a certificate");
        Files.setLastModifiedTime(cert, FileTime.fromMillis(System.currentTimeMillis() + 10_000));
        assertFalse(s.reloadTls(), "a broken file must not replace the working context");
        assertEquals("CN=other.test", servedSubject(s.port(), "localhost"), "still serving the last good certificate");
        assertFalse(s.reloadTls(), "and the same broken file is not retried every tick");
    }

    /** Certificate and key are two files, written one after the other: between them there is no pair to serve. */
    @Test void aCertificateWithoutItsKeyKeepsTheOldOne() throws Exception {
        Path cert = dir.resolve("half.pem"), key = dir.resolve("half-key.pem");
        Files.copy(certs.file("server.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(certs.file("server-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
        HttpServer s = start(WHO, TlsConfig.builder().pem(cert, key).reloadInterval(Duration.ZERO).build());
        Files.copy(certs.file("other.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(cert, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertFalse(s.reloadTls());
        assertEquals("CN=localhost", servedSubject(s.port(), "localhost"));
        Files.copy(certs.file("other-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(key, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertTrue(s.reloadTls());
        assertEquals("CN=other.test", servedSubject(s.port(), "localhost"));

        IOException atStart = assertThrows(IOException.class, () -> start(WHO, TlsConfig.builder().pem(certs.file("server.pem"), certs.file("other-key.pem")).build()));
        assertTrue(atStart.getMessage().contains("is not the key"), atStart.getMessage());
        certs.rsaKeypair("pair", "CN=pair", "dns:pair");
        certs.writePem("pair", "pair.pem", "pair-key.pem");
        assertThrows(IOException.class, () -> start(WHO, TlsConfig.builder().pem(certs.file("server.pem"), certs.file("pair-key.pem")).build()));
        start(WHO, TlsConfig.builder().pem(certs.file("pair.pem"), certs.file("pair-key.pem")).build());
    }

    @Test void theSweeperReloadsOnItsOwnWhenAnIntervalIsConfigured() throws Exception {
        Path cert = dir.resolve("auto.pem"), key = dir.resolve("auto-key.pem");
        Files.copy(certs.file("server.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(certs.file("server-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
        HttpServer s = start(WHO, TlsConfig.builder().pem(cert, key).reloadInterval(Duration.ofMillis(300)).build());
        Files.copy(certs.file("other.pem"), cert, StandardCopyOption.REPLACE_EXISTING);
        Files.copy(certs.file("other-key.pem"), key, StandardCopyOption.REPLACE_EXISTING);
        Files.setLastModifiedTime(cert, FileTime.fromMillis(System.currentTimeMillis() + 5000));
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        String subject = "";
        while (System.nanoTime() < end && !subject.equals("CN=other.test")) { Thread.sleep(200); subject = servedSubject(s.port(), "localhost"); }
        assertEquals("CN=other.test", subject);
    }

    // ------------------------------------------------------------------ configuration errors

    @Test void badConfigurationFailsAtStartWithAMessageThatSaysWhatToDo() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> TlsConfig.builder().build(), "no certificate");
        assertThrows(IllegalArgumentException.class, () -> certs.serverKeystore("server").clientAuth(TlsConfig.ClientAuth.NEED).build(), "client auth without trust anchors");
        assertThrows(IOException.class, () -> HttpServer.start(ServerConfig.builder().port(0).tls(TlsConfig.builder().keyStore(dir.resolve("nope.p12"), "x").build()).build(), WHO));
        Path pkcs1 = dir.resolve("pkcs1.pem");
        Files.writeString(pkcs1, "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n");
        IOException old = assertThrows(IOException.class, () -> HttpServer.start(ServerConfig.builder().port(0).tls(TlsConfig.builder().pem(certs.file("server.pem"), pkcs1).build()).build(), WHO));
        assertTrue(old.getMessage().contains("openssl pkcs8"), old.getMessage());
        IOException wrongPw = assertThrows(IOException.class, () -> HttpServer.start(ServerConfig.builder().port(0).tls(TlsConfig.builder().keyStore(certs.file("server.p12"), "wrong").build()).build(), WHO));
        assertTrue(wrongPw.getMessage().toLowerCase().contains("password"), wrongPw.getMessage());
    }

    // ------------------------------------------------------------------ timeouts, limits and shutdown over TLS

    @Test void aHandshakeThatNeverFinishesIsCutOff() throws Exception {
        HttpServer s = start(WHO, basic(), b -> b.headerTimeout(Duration.ofMillis(500)));
        try (Raw c = new Raw(s.port())) {
            c.send(new byte[]{0x16});                                  // starts a TLS handshake and then says nothing
            assertTrue(c.drainsToClose());
        }
        assertTrue(s.timeouts() >= 1);
    }

    @Test void slowHeadersOverTlsAreCutOff() throws Exception {
        HttpServer s = start(ECHO, basic(), b -> b.headerTimeout(Duration.ofMillis(500)));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            c.send("GET / HTTP/1.1\r\nHost: t\r\nX-Slow: ");
            assertTrue(c.drainsToClose(), "the absolute header deadline applies even though the client is still connected");
        }
    }

    @Test void idleTlsConnectionsAreClosed() throws Exception {
        HttpServer s = start(ECHO, basic(), b -> b.idleTimeout(Duration.ofMillis(500)));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertEquals(200, c.send(Raw.get("/")).read().status());
            assertTrue(c.drainsToClose());
        }
    }

    @Test void aTlsClientThatNeverReadsIsCutOffAfterTheWriteTimeout() throws Exception {
        HttpServer s = start(x -> x.response().body(new byte[96 * 1024 * 1024]), basic(), b -> b.writeTimeout(Duration.ofMillis(600)));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            c.send(Raw.get("/huge"));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (s.timeouts() == 0 && System.nanoTime() < end) Thread.sleep(50);
            assertTrue(s.timeouts() >= 1);
            while (s.activeConnections() > 0 && System.nanoTime() < end) Thread.sleep(50);
            assertEquals(0, s.activeConnections());
        }
    }

    /** In TLS 1.2 the JDK waits for the client's close_notify, and a client that owed it kept its connection for ever. */
    @Test void aClientThatDoesNotSayGoodbyeIsCutOff() throws Exception {
        HttpServer s = start(WHO, basic(), b -> b.writeTimeout(Duration.ofMillis(500)));
        for (String version : new String[] {"TLSv1.2", "TLSv1.3"}) {
            try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost", version)) {
                assertEquals(200, c.send("GET / HTTP/1.1\r\nHost: t\r\nConnection: close\r\n\r\n").read().status());
                for (int i = 0; i < 60 && s.activeConnections() > 0; i++) Thread.sleep(50);
                assertEquals(0, s.activeConnections(), version);
            }
        }
    }

    @Test void continueWaitsForTheResponsesBeforeIt() throws Exception {
        HttpServer s = start(ECHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            c.send(Raw.get("/first") + "POST /second HTTP/1.1\r\nHost: t\r\nContent-Length: 1\r\nExpect: 100-continue\r\n\r\n");
            assertEquals("GET /first body=0", c.read().text());
            assertEquals("POST /second body=1", c.send("x").read().text());
        }
    }

    /** Closing at once would reset the connection, and the client would see that instead of the 413. */
    @Test void aClientBusyUploadingStillGetsTheRefusalOverTls() throws Exception {
        HttpServer s = start(ECHO, basic());
        for (String version : new String[] {"TLSv1.3", "TLSv1.2"}) {
            try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost", version)) {
                c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 20000000\r\n\r\n");
                for (int i = 0; i < 200; i++) c.send(new byte[100_000]);       // it looks for an answer only after all this
                assertEquals(413, c.read().status(), version);
            }
            try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost", version)) {
                assertEquals(400, c.send("nonsense\r\n\r\n").read().status());
                for (int i = 0; i < 100 && s.activeConnections() > 0; i++) Thread.sleep(50);
                assertEquals(0, s.activeConnections(), version + ": it does not wait for ever for the client to close");
            }
        }
    }

    @Test void aClientThatKeepsReadingMayTakeLongerThanTheWriteTimeoutOverTls() throws Exception {
        byte[] big = new byte[20_000_000];
        HttpServer s = start(x -> x.response().body(big), basic(), b -> b.writeTimeout(Duration.ofMillis(700)));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            c.send(Raw.get("/big")).readHead();
            byte[] part = new byte[1_000_000];
            for (int i = 0; i < 20; i++) {
                assertEquals(part.length, c.stream().readNBytes(part, 0, part.length), "part " + i);
                Thread.sleep(100);
            }
        }
    }

    @Test void oversizedBodiesAndPipelineAbuseAreCutOffOverTlsToo() throws Exception {
        HttpServer s = start(ECHO, basic(), b -> b.maxBodyBytes(100).maxPipeline(3));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertEquals(413, c.send("POST / HTTP/1.1\r\nHost: t\r\nContent-Length: 101\r\n\r\n").read().status());
        }
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            StringBuilder many = new StringBuilder();
            for (int i = 0; i < 12; i++) many.append(Raw.get("/" + i));
            c.send(many.toString());
            assertTrue(c.drainsToClose());
        }
    }

    @Test void gracefulShutdownClosesIdleTlsConnectionsPromptly() throws Exception {
        HttpServer s = start(ECHO, basic());
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) {
            assertEquals(200, c.send(Raw.get("/")).read().status());
            long t0 = System.nanoTime();
            s.close();
            assertTrue(c.drainsToClose());
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0) < 1500, "idle TLS connections must not hold shutdown for the whole grace period");
        }
    }

    // ------------------------------------------------------------------ observability and in-process

    @Test void theListenerSeesTlsConnectionsAndRequests() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        AtomicReference<TlsInfo> seen = new AtomicReference<>();
        ServerListener l = new ServerListener() {
            @Override public void connectionOpened(java.net.SocketAddress r) { events.add("open"); }
            @Override public void connectionClosed(java.net.SocketAddress r) { events.add("close"); }
            @Override public void requestCompleted(Request r, int status, long nanos) { seen.set(r.tls()); events.add("done " + status); }
        };
        HttpServer s = start(ECHO, basic(), b -> b.listener(l));
        try (Raw c = Raw.tls(s.port(), certs.client(null), "localhost")) { c.send(Raw.get("/")).read(); }
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!events.contains("close") && System.nanoTime() < end) Thread.sleep(20);
        assertEquals(List.of("open", "done 200", "close"), events);
        assertNotNull(seen.get());
        assertEquals("TLSv1.3", seen.get().protocol());
    }

    @Test void inProcessRequestsCanCarryTlsInfoForTestingIdentityAwareCode() {
        TlsInfo info = new TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256", "http/1.1", "localhost", List.of());
        InProcess.Result r = InProcess.get("/").tls(info).send(x -> x.response().text(x.request().isSecure() + " " + x.request().tls().protocol()));
        assertEquals("true TLSv1.3", r.text());
        assertEquals("false null", InProcess.get("/").send(x -> x.response().text(x.request().isSecure() + " " + x.request().tls())).text());
    }
}
