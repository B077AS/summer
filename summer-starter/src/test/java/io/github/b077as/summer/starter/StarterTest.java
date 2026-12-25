package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.PlaintextPolicy;
import io.github.b077as.summer.http.TlsConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarterTest {
    @TempDir Path dir;

    private static final Handler HELLO = exchange -> exchange.response().text("scoped=" + RequestScope.isActive());

    private static ServerSettings settings(Optional<ServerSettings.Tls> tls) { return settings(tls, Optional.empty()); }

    private static ServerSettings settings(Optional<ServerSettings.Tls> tls, Optional<Integer> perAddress) {
        Optional<Integer> none = Optional.empty();
        return new ServerSettings(true, 0, Optional.of("127.0.0.1"), none, none, none, perAddress, none, none, none, none, Optional.empty(), none, true, none, none, none, Optional.empty(),
                Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), List.of(), tls, java.util.Map.of());
    }

    private static ServerSettings.Tls tls(Optional<Path> keystore, Optional<Path> certificate, PlaintextPolicy plaintext) {
        return new ServerSettings.Tls(keystore, Optional.of("changeit"), certificate, Optional.empty(), Optional.empty(), Optional.empty(),
                Optional.empty(), TlsConfig.ClientAuth.NONE, plaintext, List.of(), List.of(), Optional.empty());
    }

    private static String get(Socket socket) throws IOException {
        try (socket) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test void handlersRunInsideARequestScope() throws IOException {
        WebServer server = new WebServer(Optional.of(HELLO), settings(Optional.empty()), List.of(), List.of(), null, List.of());
        server.start();
        try {
            assertTrue(get(new Socket("127.0.0.1", server.port().orElseThrow())).endsWith("scoped=true"));
        } finally {
            server.stop();
        }
    }

    @Test void theLimitForOneAddressIsNotForAProxyInFront() throws IOException {
        for (List<String> proxies : List.of(List.<String>of(), List.of("127.0.0.0/8"))) {
            WebServer server = new WebServer(Optional.of(HELLO), settings(Optional.empty(), Optional.of(1)), List.of(), List.of(), null, proxies);
            server.start();
            int port = server.port().orElseThrow();
            try (Socket first = new Socket("127.0.0.1", port)) {
                first.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                assertEquals('H', first.getInputStream().read());
                if (proxies.isEmpty()) {
                    try (Socket second = new Socket("127.0.0.1", port)) {
                        second.setSoTimeout(5_000);
                        int read;
                        try { read = second.getInputStream().read(); } catch (java.net.SocketException reset) { read = -1; }
                        assertEquals(-1, read);
                    }
                } else {
                    assertTrue(get(new Socket("127.0.0.1", port)).endsWith("scoped=true"));
                }
            } finally {
                server.stop();
            }
        }
    }

    @Test void tlsIsSwitchedOnByPropertiesAndPlaintextRejected() throws Exception {
        Path keystore = dir.resolve("server.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        Process p = new ProcessBuilder(keytool, "-genkeypair", "-keyalg", "EC", "-alias", "s", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost,ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-storepass", "changeit",
                "-keystore", keystore.toString()).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        assertEquals(0, p.waitFor());

        WebServer server = new WebServer(Optional.of(HELLO),
                settings(Optional.of(tls(Optional.of(keystore), Optional.empty(), PlaintextPolicy.REJECT))), List.of(), List.of(), null, List.of());
        server.start();
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(keystore)) {
                store.load(in, "changeit".toCharArray());
            }
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            int port = server.port().orElseThrow();
            assertTrue(get((SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)).endsWith("scoped=true"));
            assertTrue(!get(new Socket("127.0.0.1", port)).contains("scoped="));
        } finally {
            server.stop();
        }
    }

    @Test void tlsSettingsMustNameExactlyOneKeySource() {
        assertThrows(IllegalArgumentException.class, () -> tls(Optional.empty(), Optional.empty(), PlaintextPolicy.REDIRECT));
        assertThrows(IllegalArgumentException.class, () -> tls(Optional.of(dir), Optional.of(dir), PlaintextPolicy.REDIRECT));
        assertThrows(IllegalArgumentException.class, () -> tls(Optional.empty(), Optional.of(dir), PlaintextPolicy.REDIRECT));
    }

    @Test void aRequestCannotForgeLogLines() {
        assertEquals("/a??INFO forged?[31m?", RequestLog.printable("/a\r\nINFO forged\u001b[31m\u007f"));
        assertEquals("/plain", RequestLog.printable("/plain"));
    }
}
