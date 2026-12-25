package io.github.b077as.summer.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProxyProtocolTest {
    private final List<HttpServer> servers = new ArrayList<>();
    private Path dir;
    private TestCerts certs;

    @BeforeAll void certs() throws Exception {
        dir = Files.createTempDirectory("summer-proxy-test");
        certs = TestCerts.create(dir);
    }

    @AfterEach void stopAll() { servers.forEach(HttpServer::close); servers.clear(); }

    private static final Handler WHO_AM_I = x -> x.response().text(String.valueOf(x.request().remoteAddress()) + " secure=" + x.request().isSecure());

    private HttpServer start(Handler h, Consumer<ServerConfig.Builder> tweak) throws IOException {
        ServerConfig.Builder b = ServerConfig.builder().host("127.0.0.1").port(0).loops(2).shutdownGrace(Duration.ofSeconds(2));
        tweak.accept(b);
        HttpServer s = HttpServer.start(b.build(), h);
        servers.add(s);
        return s;
    }

    private HttpServer proxied(String... trusted) throws IOException { return start(WHO_AM_I, b -> b.proxyProtocol(trusted)); }

    private static final String V1 = "PROXY TCP4 203.0.113.7 10.0.0.1 54321 443\r\n";

    // ------------------------------------------------------------------ the happy paths

    @Test void v1HeaderMakesTheClientAddressTheRemoteAddress() throws Exception {
        HttpServer s = proxied("127.0.0.0/8");
        try (Raw c = new Raw(s.port())) {
            assertEquals("/203.0.113.7:54321 secure=false", c.send(V1 + Raw.get("/")).read().text());
            assertEquals("/203.0.113.7:54321 secure=false", c.send(Raw.get("/again")).read().text(), "the claim holds for the whole connection");
        }
    }

    @Test void v2HeaderIsUnderstoodToo() throws Exception {
        HttpServer s = proxied("127.0.0.1");
        byte[] header = ProxyHeaderTest.v2(0x21, 0x11, ProxyHeaderTest.ipv4Block("198.51.100.9", "10.0.0.1", 40000, 443));
        try (Raw c = new Raw(s.port())) {
            c.send(header).send(Raw.get("/"));
            assertEquals("/198.51.100.9:40000 secure=false", c.read().text());
        }
    }

    @Test void theHeaderMayArriveInPiecesAndTogetherWithTheFirstRequest() throws Exception {
        HttpServer s = proxied("127.0.0.1");
        try (Raw c = new Raw(s.port())) {
            c.drip(V1, 2);
            assertEquals("/203.0.113.7:54321 secure=false", c.send(Raw.get("/")).read().text());
        }
        try (Raw c = new Raw(s.port())) {
            c.send(V1 + Raw.get("/1") + Raw.get("/2"));                         // header and pipelined requests in one write
            assertEquals("/203.0.113.7:54321 secure=false", c.read().text());
            assertEquals("/203.0.113.7:54321 secure=false", c.read().text());
        }
    }

    @Test void unknownAndLocalFallBackToTheTcpPeer() throws Exception {
        HttpServer s = proxied("127.0.0.1");
        try (Raw c = new Raw(s.port())) { assertTrue(c.send("PROXY UNKNOWN\r\n" + Raw.get("/")).read().text().startsWith("/127.0.0.1:")); }
        try (Raw c = new Raw(s.port())) { assertTrue(c.send(ProxyHeaderTest.v2(0x20, 0x00, new byte[0])).send(Raw.get("/")).read().text().startsWith("/127.0.0.1:")); }
    }

    @Test void theListenerSeesTheClaimedAddress() throws Exception {
        List<SocketAddress> seen = new CopyOnWriteArrayList<>();
        ServerListener l = new ServerListener() { @Override public void connectionOpened(SocketAddress r) { seen.add(r); } };
        HttpServer s = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").listener(l));
        try (Raw c = new Raw(s.port())) { c.send(V1 + Raw.get("/")).read(); }
        assertEquals(new InetSocketAddress(InetAddress.getByName("203.0.113.7"), 54321), seen.get(0));
    }

    @Test void worksTogetherWithTls() throws Exception {
        HttpServer s = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").tls(certs.serverKeystore("server").build()));
        try (Socket tcp = new Socket("127.0.0.1", s.port())) {
            tcp.getOutputStream().write(V1.getBytes(StandardCharsets.US_ASCII));      // the proxy speaks first, in clear, then the client's TLS handshake follows
            tcp.getOutputStream().flush();
            SSLSocket ssl = (SSLSocket) certs.client(null).getSocketFactory().createSocket(tcp, "localhost", s.port(), true);
            ssl.startHandshake();
            try (Raw c = new Raw(ssl)) {
                assertEquals("/203.0.113.7:54321 secure=true", c.send(Raw.get("/")).read().text());
            }
        }
    }

    @Test void plaintextAfterTheHeaderOnATlsServerStillFollowsThePlaintextPolicy() throws Exception {
        HttpServer s = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").tls(certs.serverKeystore("server").build()).plaintext(PlaintextPolicy.ALLOW));
        try (Raw c = new Raw(s.port())) { assertEquals("/203.0.113.7:54321 secure=false", c.send(V1 + Raw.get("/")).read().text()); }
    }

    // ------------------------------------------------------------------ refusals: a spoofed or missing header must never be served

    @Test void withoutAHeaderTheConnectionIsDroppedAndTheHandlerNeverRuns() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        HttpServer s = start(x -> { handled.incrementAndGet(); x.response().text("served"); }, b -> b.proxyProtocol("127.0.0.1"));
        try (Raw c = new Raw(s.port())) {
            c.send(Raw.get("/"));
            assertTrue(c.drainsToClose());
        }
        assertEquals(0, handled.get());
        assertEquals(1, s.proxyRefused());
    }

    @Test void aPeerThatIsNotATrustedProxyCannotSpoofItsAddress() throws Exception {
        AtomicInteger handled = new AtomicInteger();
        HttpServer s = start(x -> { handled.incrementAndGet(); x.response().text("served"); }, b -> b.proxyProtocol("10.0.0.0/8"));     // we connect from 127.0.0.1
        try (Raw c = new Raw(s.port())) {
            c.send(V1 + Raw.get("/"));
            assertTrue(c.drainsToClose(), "the claim is ignored AND the connection is refused");
        }
        assertEquals(0, handled.get());
        assertEquals(1, s.proxyRefused());
    }

    @Test void malformedHeadersAreDropped() throws Exception {
        HttpServer s = proxied("127.0.0.1");
        String[] bad = {"PROXY TCP4 999.1.1.1 10.0.0.1 1 2\r\n", "PROXY TCP4 abcdef 10.0.0.1 1 2\r\n", "PROXY TCP4 1.2.3.4 5.6.7.8 70000 2\r\n", "PROXY\r\n", "GET / HTTP/1.1\r\nHost: t\r\n\r\n"};
        for (String h : bad) {
            try (Raw c = new Raw(s.port())) {
                c.send(h);
                assertTrue(c.drainsToClose(), h);
            }
        }
        try (Raw c = new Raw(s.port())) { c.send(ProxyHeaderTest.v2(0x21, 0x11, new byte[3])); assertTrue(c.drainsToClose()); }
        assertTrue(s.proxyRefused() >= 6);
        try (Raw c = new Raw(s.port())) { assertEquals(200, c.send(V1 + Raw.get("/")).read().status(), "the server is fine afterwards"); }
    }

    @Test void aHeaderThatNeverCompletesHitsTheAbsoluteDeadlineEvenIfItDrips() throws Exception {
        HttpServer s = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").headerTimeout(Duration.ofMillis(600)));
        try (Raw c = new Raw(s.port())) {
            long start = System.nanoTime();
            boolean closed = false;
            try {
                for (byte b : "PROXY TCP4 203.0.113.7 10.0.0.1 54321 44".getBytes(StandardCharsets.US_ASCII)) {   // one byte every 100 ms: each read alone is well inside any per-read timeout
                    c.socket.getOutputStream().write(b);
                    c.socket.getOutputStream().flush();
                    Thread.sleep(100);
                }
            } catch (IOException e) { closed = true; }
            assertTrue(closed || c.drainsToClose(), "dripping must not keep the connection alive past the deadline");
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 4000);
        }
        assertEquals(1, s.proxyRefused());
    }

    // ------------------------------------------------------------------ configuration

    @Test void aConnectionThatSaidNothingDoesNotHoldUpShutdownAndIsClosed() throws Exception {
        HttpServer s = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").shutdownGrace(Duration.ofSeconds(5)));
        try (Raw c = new Raw(s.port())) {
            while (s.activeConnections() == 0) Thread.sleep(10);
            long start = System.nanoTime();
            s.close();
            assertTrue(System.nanoTime() - start < 3_000_000_000L, "shutdown waited for it");
            assertTrue(c.serverCloses());
        }
        HttpServer hurried = start(WHO_AM_I, b -> b.proxyProtocol("127.0.0.1").shutdownGrace(Duration.ofMillis(1)));
        try (Raw c = new Raw(hurried.port())) {
            while (hurried.activeConnections() == 0) Thread.sleep(10);
            hurried.close();
            assertTrue(c.serverCloses());
        }
        assertEquals(0, s.proxyRefused() + hurried.proxyRefused());
    }

    @Test void configurationIsStrict() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().proxyProtocol(), "enabling it without naming a trusted proxy is not possible");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().proxyProtocol("not-an-ip"));
        long t0 = System.nanoTime();
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.builder().proxyProtocol("proxy.example.com"), "a host name would mean a DNS lookup at startup");
        assertTrue(System.nanoTime() - t0 < 500_000_000L);
        assertDoesNotThrow(() -> ServerConfig.builder().proxyProtocol("10.0.0.0/8", "fd00::/8", "127.0.0.1"));
    }

    @Test void withoutProxyProtocolAHeaderIsJustAnUnknownMethod() throws Exception {
        HttpServer s = start(WHO_AM_I, b -> { });
        try (Raw c = new Raw(s.port())) { assertEquals(501, c.send(V1 + Raw.get("/")).read().status(), "PROXY is not an HTTP method"); assertTrue(c.drainsToClose()); }
    }
}
