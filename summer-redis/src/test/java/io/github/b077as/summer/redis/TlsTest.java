package io.github.b077as.summer.redis;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code rediss://}: only with a server that proves who it is. */
@Timeout(60)
class TlsTest {
    private static final String PASSWORD = "changeit";
    @TempDir static Path dir;

    @BeforeAll static void certificates() throws Exception {
        for (String name : List.of("localhost", "other.test")) {
            keytool("-genkeypair", "-alias", "it", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + name, "-ext", "SAN=dns:" + name, "-validity", "2",
                    "-keystore", name + ".p12", "-storetype", "PKCS12", "-storepass", PASSWORD);
            keytool("-exportcert", "-rfc", "-alias", "it", "-keystore", name + ".p12", "-storepass", PASSWORD, "-file", name + ".pem");
        }
    }

    private static void keytool(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
        command.addAll(List.of(arguments));
        Process p = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), said);
    }

    private static FakeServer server(String name) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve(name + ".p12"))) {
            store.load(in, PASSWORD.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return new FakeServer((command, out, socket) -> null, context.getServerSocketFactory().createServerSocket(0, 50, InetAddress.getLoopbackAddress()));
    }

    private static Redis redis(String url, String trust) {
        return new Redis(url, "", "secret", Duration.ofSeconds(3), "", "1MB", trust.isEmpty() ? "" : dir.resolve(trust).toString(), false, "", "");
    }

    private static String refused(Redis redis) {
        String said = assertThrows(RedisException.class, redis::ready).getMessage();
        redis.close();
        return said;
    }

    @Test void theRightOne() throws Exception {
        try (var server = server("localhost"); Redis redis = redis("rediss://localhost:" + server.port(), "localhost.pem")) {
            redis.ready();
            assertEquals("OK", redis.run("SET", "a", "b"));
            assertEquals(List.of("HELLO", "3", "AUTH", "default", "secret"), server.commands.getFirst());
        }
    }

    /** The password is never said to them. */
    @Test void nobodyElse() throws Exception {
        try (var other = server("other.test"); var unknown = server("localhost")) {
            String said = refused(redis("rediss://localhost:" + other.port(), "other.test.pem"));
            assertTrue(said.contains("localhost"), said);       // trusted, but not as this host
            refused(redis("rediss://localhost:" + unknown.port(), "other.test.pem"));
            refused(redis("rediss://localhost:" + unknown.port(), ""));
            refused(redis("rediss://127.0.0.1:" + unknown.port(), "localhost.pem"));
            assertEquals(List.of(), other.commands);
            assertEquals(List.of(), unknown.commands);
        }
    }

    @Test void encryptedOnOneSideOnly() throws Exception {
        try (var plain = new FakeServer((command, out, socket) -> null); var secure = server("localhost")) {
            refused(redis("rediss://localhost:" + plain.port(), "localhost.pem"));
            assertEquals(List.of(), plain.commands);
            refused(redis("redis://localhost:" + secure.port(), ""));
        }
    }

    @Test void aFileWithoutCertificates() throws IOException {
        Files.writeString(dir.resolve("empty.pem"), "");
        for (String file : List.of("empty.pem", "none.pem")) {
            assertTrue(assertThrows(IllegalStateException.class, () -> redis("rediss://localhost:1", file)).getMessage().startsWith("redis.trust-certificates: "));
        }
    }
}
