package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.TlsInfo;
import io.github.b077as.summer.security.ApiKeys;
import io.github.b077as.summer.security.JdbcRefreshStore;
import io.github.b077as.summer.security.MemoryRefreshStore;
import io.github.b077as.summer.security.RefreshStore;
import io.github.b077as.summer.security.Tokens;
import io.github.b077as.summer.security.Users;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTP Basic, API keys, client certificates, access and refresh tokens, and what is reported about them. */
class TokensTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.http.*; import io.github.b077as.summer.core.*; ";
    private static final String SECRET = "0123456789abcdef0123456789abcdef";

    private static final String ACCOUNT = "public record Account(String id, String passwordHash) implements User { }";
    private static final String STORE = "@Component public class Accounts implements UserStore, java.util.function.Consumer<String> {"
            + " private final Map<String, Account> all = new HashMap<>();"
            + " public Accounts() { all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"secret\"))); }"
            + " public synchronized Optional<Account> byId(String id) { return Optional.ofNullable(all.get(id)); }"
            + " public synchronized Optional<Account> byLogin(String login) { return Optional.ofNullable(all.get(login)); }"
            + " public synchronized void accept(String change) { if (change.equals(\"gone\")) all.remove(\"ann\");"
            + "   else all.put(\"ann\", new Account(\"ann\", Passwords.hash(change))); } }";
    private static final String API = "@Controller public class Api {"
            + " @Get(\"/me\") String me() { return Auth.id(); }"
            + " @Post(\"/change\") String change() { return \"changed\"; } }";
    private static final String LOG = "@Component public class Log implements java.util.function.Supplier<String> {"
            + " private final StringBuilder seen = new StringBuilder();"
            + " @On public synchronized void on(SecurityEvent e) { seen.append(e).append('\\n'); if (e instanceof SecurityEvent.LoggedOut) throw new IllegalStateException(\"a broken listener\"); }"
            + " public synchronized String get() { return seen.toString(); } }";

    private Compile compile(String use, String... sources) throws Exception {
        String[] all = new String[sources.length + 1];
        all[0] = IMPORTS + "@App @Use(" + use + ") public class Main { }";
        for (int i = 0; i < sources.length; i++) all[i + 1] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all).expectSuccess();
    }

    private static String basic(String login, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((login + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    private static InProcess.Result me(Handler h, String header, String value) { return InProcess.get("/me").header(header, value).send(h); }

    private static InProcess.Result form(Handler h, String path, String body) {
        return InProcess.post(path).header("Content-Type", "application/x-www-form-urlencoded").body(body).send(h);
    }

    private static String field(InProcess.Result result, String name) {
        assertEquals(200, result.status(), result.text());
        var found = Pattern.compile("\"" + name + "\":\"([^\"]+)\"").matcher(result.text());
        assertTrue(found.find(), result.text());
        return found.group(1);
    }

    // ------------------------------------------------------------------ Basic

    @Test void basicChecksThePasswordOnceAndNoticesAChangeAtOnce() throws Exception {
        Compile c = compile("BasicAuth.class", API, ACCOUNT, STORE, LOG);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "5").start()) {
            Handler h = app.get(Handler.class);
            var none = InProcess.get("/me").send(h);
            assertEquals(401, none.status());
            assertTrue(none.header("WWW-Authenticate").startsWith("Basic "));
            var burst = new AtomicInteger();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 40; i++) {
                    threads.submit(() -> {
                        if (me(h, "Authorization", basic("ann", "secret")).status() == 200) burst.incrementAndGet();
                    });
                }
            }
            assertEquals(40, burst.get(), "a burst of right first requests is not guessing");
            assertEquals(1, c.value(app, "t.Log").toString().lines().filter(l -> l.startsWith("LoggedIn")).count());
            assertEquals(200, me(h, "Authorization", "basic " + basic("ann", "secret").substring(6)).status());
            assertEquals(401, me(h, "Authorization", "Basic !!!").status());
            assertEquals(401, me(h, "Authorization", "Basic " + Base64.getEncoder().encodeToString("ann".getBytes())).status());
            assertEquals(401, InProcess.get("/me").header("Authorization", basic("ann", "secret"))
                    .header("Authorization", basic("ann", "secret")).send(h).status());
            c.change(app, "t.Accounts", "another");
            assertEquals(401, me(h, "Authorization", basic("ann", "secret")).status(), "the old password, though remembered");
            assertEquals(200, me(h, "Authorization", basic("ann", "another")).status());
            for (int i = 0; i < 5; i++) me(h, "Authorization", basic("ann", "guess" + i));
            var blocked = me(h, "Authorization", basic("ann", "guess"));
            assertEquals(429, blocked.status());
            assertTrue(Long.parseLong(blocked.header("Retry-After")) > 0);
            String seen = c.value(app, "t.Log").toString();
            assertTrue(seen.contains("LoginFailed[login=ann, method=basic") && seen.contains("LockedOut[login=ann"), seen);
            assertTrue(!seen.contains("guess") && !seen.contains("secret") && !seen.contains("another"), seen);
        }
    }

    @Test void anotherSiteCannotUseABrowsersBasicLogin() throws Exception {
        Compile c = compile("BasicAuth.class", API, ACCOUNT, STORE);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var forged = InProcess.post("/change").header("Authorization", basic("ann", "secret")).header("Sec-Fetch-Site", "cross-site");
            assertEquals(403, forged.send(h).status());
            assertEquals(200, InProcess.post("/change").header("Authorization", basic("ann", "secret")).send(h).status());
        }
    }

    // ------------------------------------------------------------------ API keys and certificates

    @Test void anApiKeyStandsForItsAccount() throws Exception {
        ApiKeys.Key key = ApiKeys.generate();
        assertTrue(!key.toString().contains(key.key()));
        Compile c = compile("ApiKeys.class", API, "@Component public class Keys implements ApiKeyStore { private final String hash;"
                + " public Keys(@Config(\"test.hash\") String hash) { this.hash = hash; }"
                + " public Optional<User> byKeyHash(String h) { return h.equals(hash) ? Optional.of(User.of(\"robot\")) : Optional.empty(); } }");
        try (Container app = c.app("t.MainWiring").property("test.hash", key.hash()).start()) {
            Handler h = app.get(Handler.class);
            assertEquals("robot", me(h, "X-API-Key", key.key()).text());
            assertEquals(401, InProcess.get("/me").send(h).status());
            for (String wrong : List.of(ApiKeys.generate().key(), key.hash(), "key_short", key.key() + "x", "")) {
                assertEquals(401, me(h, "X-API-Key", wrong).status(), wrong);
            }
            assertEquals(401, InProcess.get("/me").header("X-API-Key", key.key()).header("X-API-Key", key.key()).send(h).status());
        }
    }

    @Test void aClientCertificateStandsForItsUser() throws Exception {
        X509Certificate certificate = someCertificate();
        TlsInfo tls = new TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256", "http/1.1", "here", List.of(certificate));
        Compile c = compile("CertificateAuth.class", API, "@Component public class Certs implements CertificateUsers {"
                + " public Optional<User> byCertificate(java.security.cert.X509Certificate c) { return Optional.of(User.of(\"machine\")); } }");
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("machine", InProcess.get("/me").tls(tls).send(h).text());
            assertEquals(401, InProcess.get("/me").send(h).status());
            assertEquals(403, InProcess.post("/change").tls(tls).header("Sec-Fetch-Site", "cross-site").send(h).status());
            assertEquals(200, InProcess.post("/change").tls(tls).send(h).status());
        }
    }

    private static X509Certificate someCertificate() throws Exception {
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init((KeyStore) null);
        return ((X509TrustManager) factory.getTrustManagers()[0]).getAcceptedIssuers()[0];
    }

    // ------------------------------------------------------------------ HTTPS

    @Test void credentialsNeedHttpsExceptOnThisMachine() throws Exception {
        Compile c = compile("{BasicAuth.class, TokenLogin.class}", API, ACCOUNT, STORE);
        var away = new InetSocketAddress("192.0.2.1", 5000);
        var here = new InetSocketAddress("127.0.0.1", 5000);
        var tls = new TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256", "http/1.1", "here", List.of());
        String right = basic("ann", "secret");
        try (Container app = c.app("t.MainWiring").property("web.forwarded.trusted", "10.0.0.1").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(200, me(h, "Authorization", right).status(), "in process");
            assertEquals(403, InProcess.get("/me").from(away).header("Authorization", right).send(h).status());
            assertEquals(403, InProcess.post("/token").from(away).header("Content-Type", "application/x-www-form-urlencoded")
                    .body("login=ann&password=secret").send(h).status());
            assertEquals(200, InProcess.get("/me").from(away).tls(tls).header("Authorization", right).send(h).status());
            for (String host : List.of("localhost:8080", "127.0.0.1", "[::1]:8080", "app.localhost")) {
                assertEquals(200, InProcess.get("/me").from(here).header("Host", host).header("Authorization", right).send(h).status(), host);
            }
            // a proxy on this machine must not make the internet look local
            for (String host : List.of("shop.example", "localhost.evil.example", "127.0.0.1.nip.io")) {
                assertEquals(403, InProcess.get("/me").from(here).header("Host", host).header("Authorization", right).send(h).status(), host);
            }
            assertEquals(403, InProcess.get("/me").from(here).header("Host", "localhost").header("X-Forwarded-For", "192.0.2.1")
                    .header("Authorization", right).send(h).status());
            var proxy = new InetSocketAddress("10.0.0.1", 5000);
            assertEquals(200, InProcess.get("/me").from(proxy).header("X-Forwarded-Proto", "https").header("Authorization", right).send(h).status());
            assertEquals(403, InProcess.get("/me").from(proxy).header("X-Forwarded-Proto", "http").header("Authorization", right).send(h).status());
            assertEquals(403, InProcess.get("/me").from(away).header("X-Forwarded-Proto", "https").header("Authorization", right).send(h).status(),
                    "only a listed proxy is believed");
        }
        try (Container app = c.app("t.MainWiring").property("security.require-https", "false").start()) {
            assertEquals(200, InProcess.get("/me").from(away).header("Authorization", right).send(app.get(Handler.class)).status());
        }
    }

    // ------------------------------------------------------------------ tokens

    @Test void tokensAreIssuedRefreshedAndEnded() throws Exception {
        Compile c = compile("TokenLogin.class", API, ACCOUNT, STORE, LOG);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, form(h, "/token", "login=ann&password=no").status());
            var issued = form(h, "/token", "login=ann&password=secret");
            assertEquals("no-store", issued.header("Cache-Control"));
            assertEquals("Bearer", field(issued, "token_type"));
            String access = field(issued, "access_token");
            String refresh = field(issued, "refresh_token");
            assertEquals("ann", me(h, "Authorization", "Bearer " + access).text());
            var second = form(h, "/token/refresh", "refresh_token=" + refresh);
            String next = field(second, "refresh_token");
            assertNotEquals(refresh, next);
            // the old one comes back: somebody has a copy, so the whole login ends
            assertEquals(401, form(h, "/token/refresh", "refresh_token=" + refresh).status());
            assertEquals(401, form(h, "/token/refresh", "refresh_token=" + next).status());
            assertTrue(c.value(app, "t.Log").toString().contains("TokenReused[userId=ann]"));

            String third = field(form(h, "/token", "login=ann&password=secret"), "refresh_token");
            assertEquals(204, form(h, "/token/revoke", "refresh_token=" + third).status(), "though a listener throws");
            assertEquals(401, form(h, "/token/refresh", "refresh_token=" + third).status());
            String fourth = field(form(h, "/token", "login=ann&password=secret"), "refresh_token");
            app.get(Users.class).logoutAll("ann");
            assertEquals(401, form(h, "/token/refresh", "refresh_token=" + fourth).status());
            for (String junk : List.of("", "x", "a.b", refresh.substring(1))) {
                assertEquals(401, form(h, "/token/refresh", "refresh_token=" + junk).status(), junk);
            }
            c.change(app, "t.Accounts", "gone");
            assertEquals(401, me(h, "Authorization", "Bearer " + access).status(), "a removed user is out at once");
        }
    }

    private static String encode(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String forge(String header, String claims, byte[] key) throws Exception {
        String input = encode(header) + "." + encode(claims);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return input + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
    }

    @Test void rejectedTokensAreRecorded() throws Exception {
        Compile c = compile("TokenLogin.class", API, ACCOUNT, STORE, LOG);
        try (Container app = c.app("t.MainWiring").property("security.jwt.secret", SECRET).start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, me(h, "Authorization", "Bearer a.b.c").status());
            var refused = InProcess.post("/token/refresh").header("Content-Type", "application/x-www-form-urlencoded")
                    .body("refresh_token=" + "A".repeat(22) + "." + "B".repeat(43)).send(h);
            assertEquals(401, refused.status(), refused.text());
            String seen = c.value(app, "t.Log").toString();
            assertTrue(seen.contains("LoginFailed[login=, method=token"), seen);
            assertTrue(seen.contains("LoginFailed[login=, method=refresh"), seen);
        }
    }

    @Test void onlyOurOwnUnchangedTokenInTimeIsAccepted() throws Exception {
        Compile c = compile("Tokens.class", API, ACCOUNT, STORE);
        try (Container app = c.app("t.MainWiring").property("security.jwt.secret", SECRET).start()) {
            Handler h = app.get(Handler.class);
            byte[] key = SECRET.getBytes(StandardCharsets.UTF_8);
            long now = System.currentTimeMillis() / 1000;
            String header = "{\"alg\":\"HS256\",\"typ\":\"at+jwt\"}";
            String claims = "{\"iss\":\"summer\",\"aud\":\"summer\",\"sub\":\"ann\",\"exp\":" + (now + 60) + "}";
            assertEquals("ann", me(h, "Authorization", "Bearer " + forge(header, claims, key)).text(), "the forging itself is right");
            String good = forge(header, claims, key);
            String[] parts = good.split("\\.");
            List<String> bad = List.of(
                    encode("{\"alg\":\"none\",\"typ\":\"at+jwt\"}") + "." + parts[1] + ".",
                    forge("{\"alg\":\"none\",\"typ\":\"at+jwt\"}", claims, key),
                    forge("{\"alg\":\"HS256\",\"typ\":\"JWT\"}", claims, key),
                    forge("{\"alg\":\"HS256\",\"typ\":\"at+jwt\",\"crit\":[\"x\"]}", claims, key),
                    forge("{\"alg\":\"HS256\",\"alg\":\"none\",\"typ\":\"at+jwt\"}", claims, key),
                    forge(header, claims, "another key, also thirty two bytes".getBytes()),
                    parts[0] + "." + encode(claims.replace("ann", "root")) + "." + parts[2],
                    good + "=", good + ".x", parts[0] + "." + parts[1], parts[0] + "." + parts[1] + ".",
                    forge(header, claims.replace("\"exp\":" + (now + 60), "\"exp\":" + (now - 60)), key),
                    forge(header, claims.replace(",\"exp\":" + (now + 60), ""), key),
                    forge(header, claims.replace("}", ",\"nbf\":" + (now + 600) + "}"), key),
                    forge(header, claims.replace("\"iss\":\"summer\"", "\"iss\":\"other\""), key),
                    forge(header, claims.replace("\"aud\":\"summer\"", "\"aud\":\"other\""), key),
                    forge(header, claims.replace("\"sub\":\"ann\"", "\"sub\":\"ann\",\"sub\":\"root\""), key),
                    forge(header, "[1]", key), "a.b.c", "x".repeat(9000) + ".a.b");
            for (String token : bad) assertEquals(401, me(h, "Authorization", "Bearer " + token).status(), token);
            // a key named by the token is never looked for
            assertEquals("ann", me(h, "Authorization", "Bearer " + forge("{\"alg\":\"HS256\",\"typ\":\"at+jwt\",\"kid\":\"../../etc/passwd\"}", claims, key)).text());
        }
        var weak = compile("Tokens.class", API, ACCOUNT, STORE).app("t.MainWiring").property("security.jwt.secret", "short");
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class, weak::start);
    }

    @Test void publicKeyAlgorithms() throws Exception {
        Compile c = compile("TokenLogin.class", API, ACCOUNT, STORE);
        for (String algorithm : List.of("RS256", "ES256", "EdDSA")) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm.equals("RS256") ? "RSA" : algorithm.equals("ES256") ? "EC" : "Ed25519");
            if (algorithm.equals("RS256")) generator.initialize(2048);
            if (algorithm.equals("ES256")) generator.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair pair = generator.generateKeyPair();
            Path open = pem(algorithm + ".pub", "PUBLIC KEY", pair.getPublic().getEncoded());
            Path closed = pem(algorithm + ".key", "PRIVATE KEY", pair.getPrivate().getEncoded());
            try (Container app = c.app("t.MainWiring").property("security.jwt.algorithm", algorithm)
                    .property("security.jwt.public-key", open.toString()).property("security.jwt.private-key", closed.toString()).start()) {
                Handler h = app.get(Handler.class);
                String access = field(form(h, "/token", "login=ann&password=secret"), "access_token");
                assertEquals("ann", me(h, "Authorization", "Bearer " + access).text(), algorithm);
                // the public key is public: signing with it as an HMAC secret must get nowhere
                String claims = new String(Base64.getUrlDecoder().decode(access.split("\\.")[1]), StandardCharsets.UTF_8);
                for (byte[] secret : List.of(pair.getPublic().getEncoded(), Files.readAllBytes(open))) {
                    String confused = forge("{\"alg\":\"HS256\",\"typ\":\"at+jwt\"}", claims, secret);
                    assertEquals(401, me(h, "Authorization", "Bearer " + confused).status(), algorithm);
                }
            }
        }
    }

    private Path pem(String name, String label, byte[] der) throws Exception {
        return Files.writeString(dir.resolve(name), "-----BEGIN " + label + "-----\n"
                + Base64.getMimeEncoder().encodeToString(der) + "\n-----END " + label + "-----\n");
    }

    @Test void oneRefreshTokenGivesOneSuccessorHoweverManyAsk() {
        String url = TestDb.fresh();
        for (RefreshStore[] instances : List.of(new RefreshStore[]{new MemoryRefreshStore()},
                new RefreshStore[]{new JdbcRefreshStore(TestDb.at(url), true), new JdbcRefreshStore(TestDb.at(url), true)})) {
            long later = System.currentTimeMillis() + 60_000;
            instances[0].create("login", "ann", "first", later);
            var won = new AtomicInteger();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 20; i++) {
                    int n = i;
                    threads.submit(() -> {
                        if (instances[n % instances.length].rotate("login", "first", "next" + n, System.currentTimeMillis()) != null) {
                            won.incrementAndGet();
                        }
                    });
                }
            }
            assertEquals(1, won.get());
            assertEquals("ann", instances[0].revoke("login", System.currentTimeMillis()));
            assertEquals(null, instances[0].revoke("login", System.currentTimeMillis()), "told once");
            instances[0].create("old", "ann", "h", 1);
            assertEquals(null, instances[0].rotate("old", "h", "i", System.currentTimeMillis()), "expired");
        }
    }

    @Test void tokensWorkAcrossInstancesThatShareTheDatabase() throws Exception {
        Compile c = compile("TokenLogin.class", API, ACCOUNT, STORE,
                "@Module public class Database { @Provide javax.sql.DataSource source(@Config(\"db.url\") String url) {"
                        + " return io.github.b077as.summer.processor.TestDb.at(url); } }");
        String url = TestDb.fresh();
        try (Container one = c.app("t.MainWiring").property("db.url", url).property("security.store", "database").property("security.jwt.secret", SECRET).start();
             Container two = c.app("t.MainWiring").property("db.url", url).property("security.store", "database").property("security.jwt.secret", SECRET).start()) {
            var issued = form(one.get(Handler.class), "/token", "login=ann&password=secret");
            assertEquals("ann", me(two.get(Handler.class), "Authorization", "Bearer " + field(issued, "access_token")).text());
            String refresh = field(issued, "refresh_token");
            two.get(Tokens.class).revoke(refresh);
            assertEquals(401, form(one.get(Handler.class), "/token/refresh", "refresh_token=" + refresh).status());
        }
    }
}
