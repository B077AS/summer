package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.HttpServer;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.ServerConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.EdECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tokens somebody else issues: what is accepted, and what a stale or hostile key set can do. */
class IssuerTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; ";
    private static final String API = "@Controller public class Api {"
            + " @Get(\"/me\") String me() { return Auth.id(); }"
            + " @Get(\"/admin\") @Allow(\"admin\") String admin() { return \"admin\"; }"
            + " @Get(\"/read\") @Can(\"read\") String read() { return \"read\"; } }";

    private HttpServer server;
    private String url;
    private volatile String keys = "{\"keys\":[]}";
    private volatile String discovery;
    private volatile int status = 200;
    private volatile boolean stall;
    private volatile int slow;
    private final AtomicInteger fetched = new AtomicInteger();

    @BeforeEach void issuer() throws Exception {
        server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).shutdownGrace(java.time.Duration.ofMillis(200)).build(), exchange -> {
            String path = exchange.request().rawPath();
            if (path.equals("/keys")) fetched.incrementAndGet();
            if (path.equals("/keys") && stall) {
                exchange.response().stream(out -> {
                    out.write("{\"keys\":[         ".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                return;
            }
            if (slow > 0) java.util.concurrent.locks.LockSupport.parkNanos(slow * 1_000_000L);
            if (path.equals("/moved")) {
                exchange.response().status(302).setHeader("Location", url + "/keys").body("");
                return;
            }
            exchange.response().status(status).contentType("application/json")
                    .body(path.equals("/keys") ? keys : path.equals("/.well-known/openid-configuration") ? discovery : "{}");
        });
        url = "http://127.0.0.1:" + server.port();
        discovery = "{\"issuer\":\"" + url + "\",\"jwks_uri\":\"" + url + "/keys\"}";
    }

    @AfterEach void stop() { server.close(); }

    private static String b64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static String b64(String text) { return b64(text.getBytes(StandardCharsets.UTF_8)); }

    private static String number(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return b64(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static KeyPair pair(String algorithm, int bits) throws Exception {
        var generator = KeyPairGenerator.getInstance(algorithm.equals("RS256") ? "RSA" : algorithm.equals("ES256") ? "EC" : "Ed25519");
        if (algorithm.equals("RS256")) generator.initialize(bits);
        if (algorithm.equals("ES256")) generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static String jwk(String id, KeyPair pair) {
        return switch (pair.getPublic()) {
            case RSAPublicKey rsa -> "{\"kty\":\"RSA\",\"use\":\"sig\",\"kid\":\"" + id + "\",\"n\":\"" + number(rsa.getModulus())
                    + "\",\"e\":\"" + number(rsa.getPublicExponent()) + "\"}";
            case ECPublicKey ec -> "{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"" + id + "\",\"x\":\"" + number(ec.getW().getAffineX())
                    + "\",\"y\":\"" + number(ec.getW().getAffineY()) + "\"}";
            case EdECPublicKey ed -> {
                byte[] encoded = ed.getEncoded();
                yield "{\"kty\":\"OKP\",\"crv\":\"Ed25519\",\"kid\":\"" + id + "\",\"x\":\""
                        + b64(Arrays.copyOfRange(encoded, encoded.length - 32, encoded.length)) + "\"}";
            }
            default -> throw new IllegalStateException();
        };
    }

    private void publish(String... jwks) { keys = "{\"keys\":[" + String.join(",", jwks) + "]}"; }

    private static String token(String algorithm, String id, KeyPair pair, String claims) throws Exception {
        String input = b64("{\"alg\":\"" + algorithm + "\",\"kid\":\"" + id + "\",\"typ\":\"JWT\"}") + "." + b64(claims);
        var signature = Signature.getInstance(algorithm.equals("RS256") ? "SHA256withRSA"
                : algorithm.equals("ES256") ? "SHA256withECDSAinP1363Format" : "Ed25519");
        signature.initSign(pair.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + b64(signature.sign());
    }

    private String claims(String more) {
        return "{\"iss\":\"" + url + "\",\"aud\":\"shop\",\"sub\":\"ann\",\"exp\":" + (System.currentTimeMillis() / 1000 + 60) + more + "}";
    }

    private Compile compile(String... more) throws Exception {
        String[] all = new String[more.length + 2];
        all[0] = IMPORTS + "@App @Use(TrustedIssuer.class) public class Main { }";
        all[1] = IMPORTS + API;
        for (int i = 0; i < more.length; i++) all[i + 2] = IMPORTS + more[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all).expectSuccess();
    }

    private Container start(Compile c, String... properties) throws Exception {
        var app = c.app("t.MainWiring").property("security.issuer.url", url).property("security.issuer.audience", "shop");
        for (int i = 0; i < properties.length; i += 2) app.property(properties[i], properties[i + 1]);
        return app.start();
    }

    private static int get(Handler h, String path, String token) {
        return InProcess.get(path).header("Authorization", "Bearer " + token).send(h).status();
    }

    @Test void theKeysAreDiscoveredAndTheClaimsBecomeTheUser() throws Exception {
        for (String algorithm : List.of("RS256", "ES256", "EdDSA")) {
            KeyPair pair = pair(algorithm, 2048);
            publish(jwk("one", pair));
            try (Container app = start(compile(), "security.issuer.roles-claim", "realm_access.roles")) {
                Handler h = app.get(Handler.class);
                String plain = token(algorithm, "one", pair, claims(""));
                assertEquals("ann", InProcess.get("/me").header("Authorization", "Bearer " + plain).send(h).text(), algorithm);
                assertEquals(403, get(h, "/admin", plain));
                assertEquals(403, get(h, "/read", plain));
                String rich = token(algorithm, "one", pair, claims(",\"scope\":\"read write\",\"realm_access\":{\"roles\":[\"admin\"]},\"x\":null"));
                assertEquals(200, get(h, "/admin", rich));
                assertEquals(200, get(h, "/read", rich));
            }
        }
    }

    @Test void onlyTheIssuersTokensForThisAudienceInTime() throws Exception {
        KeyPair pair = pair("RS256", 2048);
        publish(jwk("one", pair));
        try (Container app = start(compile())) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/me", token("RS256", "one", pair, claims(""))));
            String good = claims("");
            for (String bad : List.of(good.replace("\"shop\"", "\"other\""), good.replace("\"iss\":\"" + url, "\"iss\":\"" + url + "x"),
                    claims(",\"nbf\":" + (System.currentTimeMillis() / 1000 + 600)), good.replaceAll("\"exp\":\\d+", "\"exp\":1"),
                    good.replace("\"sub\":\"ann\",", ""))) {
                assertEquals(401, get(h, "/me", token("RS256", "one", pair, bad)), bad);
            }
            assertEquals(401, get(h, "/me", token("RS256", "one", pair("RS256", 2048), good)), "another key");
            assertEquals(401, get(h, "/me", b64("{\"alg\":\"none\"}") + "." + b64(good) + "."));
            // the public key is public: as an HMAC secret it must open nothing
            String input = b64("{\"alg\":\"HS256\",\"kid\":\"one\"}") + "." + b64(good);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(pair.getPublic().getEncoded(), "HmacSHA256"));
            assertEquals(401, get(h, "/me", input + "." + b64(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)))));
        }
    }

    /** The answer starts and never ends: once held a lock for ever, and every request that needed a key with it. */
    @Test void anIssuerThatStopsMidAnswerIsGivenUpOn() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        stall = true;
        try (Container app = start(compile(), "security.issuer.pause", "50ms")) {
            Handler h = app.get(Handler.class);
            String token = token("ES256", "one", pair, claims(""));
            var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> get(h, "/me", token));
            assertEquals(503, first.get(12, java.util.concurrent.TimeUnit.SECONDS));
            stall = false;
            Thread.sleep(100);
            assertEquals(200, get(h, "/me", token));
        }
    }

    /** With one registration for the web app and the API, an ID token has the audience of an access token. */
    @Test void anotherKindOfTokenForThisAudienceIsNotAnAccessToken() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        try (Container app = start(compile())) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/me", token("ES256", "one", pair, claims(",\"typ\":\"Bearer\""))));
            for (String mark : List.of("\"at_hash\":\"x\"", "\"c_hash\":\"x\"", "\"typ\":\"ID\"", "\"typ\":\"Refresh\"", "\"typ\":\"Logout\"",
                    "\"events\":{\"http://schemas.openid.net/event/backchannel-logout\":{}}")) {
                assertEquals(401, get(h, "/me", token("ES256", "one", pair, claims("," + mark))), mark);
            }
        }
    }

    /** Entra puts no at_hash and no typ into an ID token, only the nonce of the login. Older Keycloaks put it into access tokens too. */
    @Test void aNonceTellsAnIdTokenUnlessItSaysItIsAnAccessToken() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        try (Container app = start(compile())) {
            Handler h = app.get(Handler.class);
            assertEquals(401, get(h, "/me", token("ES256", "one", pair, claims(",\"nonce\":\"x\""))));
            for (String more : List.of("\"typ\":\"Bearer\"", "\"scp\":\"read\"")) {
                assertEquals(200, get(h, "/me", token("ES256", "one", pair, claims(",\"nonce\":\"x\"," + more))), more);
            }
        }
    }

    /** Nobody called for longer than old keys are good for, then several at once: one fetches, the others wait for it. */
    @Test void afterALongSilenceNobodyIsRefusedWhileTheKeysAreFetched() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        try (Container app = start(compile(), "security.issuer.refresh", "100ms", "security.issuer.pause", "1ms",
                "security.issuer.max-stale", "100ms")) {
            Handler h = app.get(Handler.class);
            String token = token("ES256", "one", pair, claims(""));
            assertEquals(200, get(h, "/me", token));
            Thread.sleep(300);
            slow = 50;
            var statuses = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
            try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 10; i++) threads.submit(() -> statuses.add(get(h, "/me", token)));
            }
            assertEquals(java.util.Collections.nCopies(10, 200), List.copyOf(statuses));
        }
    }

    /** Auth0 wants a claim of one's own to be named like a web address, dots and all. */
    @Test void rolesMayBeInAClaimWithDotsInItsName() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        try (Container app = start(compile(), "security.issuer.roles-claim", "https://shop.example/roles")) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/admin", token("ES256", "one", pair, claims(",\"https://shop.example/roles\":[\"admin\"]"))));
            assertEquals(403, get(h, "/admin", token("ES256", "one", pair, claims(",\"roles\":[\"admin\"]"))));
        }
    }

    @Test void aNewKeyIsPickedUpAndAFloodOfUnknownOnesAsksOnce() throws Exception {
        KeyPair old = pair("ES256", 0);
        KeyPair next = pair("ES256", 0);
        publish(jwk("old", old));
        try (Container app = start(compile(), "security.issuer.pause", "300ms")) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/me", token("ES256", "old", old, claims(""))));
            publish(jwk("old", old), jwk("new", next));
            Thread.sleep(400);
            assertEquals(200, get(h, "/me", token("ES256", "new", next, claims(""))));
            int before = fetched.get();
            Thread.sleep(400);
            for (int i = 0; i < 30; i++) assertEquals(401, get(h, "/me", token("ES256", "made-up-" + i, old, claims(""))));
            assertTrue(fetched.get() - before <= 2, fetched.get() - before + " fetches");
        }
    }

    @Test void aRemovedKeyStopsAndASilentIssuerIsTrustedOnlySoLong() throws Exception {
        KeyPair one = pair("ES256", 0);
        KeyPair two = pair("ES256", 0);
        publish(jwk("one", one), jwk("two", two));
        try (Container app = start(compile(), "security.issuer.refresh", "200ms", "security.issuer.pause", "50ms",
                "security.issuer.max-stale", "600ms")) {
            Handler h = app.get(Handler.class);
            String first = token("ES256", "one", one, claims(""));
            String second = token("ES256", "two", two, claims(""));
            assertEquals(200, get(h, "/me", first));
            publish(jwk("two", two));
            Thread.sleep(300);
            assertEquals(401, get(h, "/me", first), "revoked by the issuer");
            status = 500;
            Thread.sleep(300);
            assertEquals(200, get(h, "/me", second), "the issuer is down for a moment");
            Thread.sleep(700);
            assertEquals(503, get(h, "/me", second), "down for too long");
            status = 200;
            Thread.sleep(100);
            assertEquals(200, get(h, "/me", second));
        }
    }

    @Test void aHostileKeySetIsNotBelieved() throws Exception {
        KeyPair weak = pair("RS256", 1024);
        KeyPair good = pair("RS256", 2048);
        String token = token("RS256", "one", good, claims(""));
        Compile c = compile();
        record Case(String name, String keys, String jwks) { }
        String set = "{\"keys\":[" + jwk("one", good) + "]}";
        for (Case bad : List.of(
                new Case("weak", "{\"keys\":[" + jwk("one", weak) + "]}", "/keys"),
                new Case("for encryption", set.replace("\"use\":\"sig\"", "\"use\":\"enc\""), "/keys"),
                new Case("carries the private half", set.replace("\"kty\"", "\"d\":\"AQAB\",\"kty\""), "/keys"),
                new Case("another algorithm", set.replace("\"kty\"", "\"alg\":\"PS256\",\"kty\""), "/keys"),
                new Case("too large", set.replace("]}", "],\"pad\":\"" + "x".repeat(300_000) + "\"}"), "/keys"),
                new Case("not keys", "[1,2]", "/keys"),
                new Case("a redirect", set, "/moved"))) {
            keys = bad.keys;
            try (Container app = start(c, "security.issuer.jwks", url + bad.jwks)) {
                int status = get(app.get(Handler.class), "/me", bad.name.equals("weak") ? token("RS256", "one", weak, claims("")) : token);
                assertTrue(status == 401 || status == 503, bad.name + " " + status);
            }
        }
        publish(jwk("one", good));
        discovery = discovery.replace("\"issuer\":\"" + url, "\"issuer\":\"" + url + "/other");
        try (Container app = start(c)) {
            assertEquals(503, get(app.get(Handler.class), "/me", token), "a discovery document for someone else");
        }
    }

    @Test void theConfigurationHasToBeSafe() throws Exception {
        Compile c = compile();
        var noAudience = c.app("t.MainWiring").property("security.issuer.url", url);
        assertThrows(Exception.class, noAudience::start);
        for (String[] bad : new String[][]{{"security.issuer.jwks", "http://keys.example/jwks"}, {"security.issuer.jwks", "http://127.keys.example/jwks"}, {"security.issuer.url", "http://login.example"},
                {"security.issuer.algorithms", "HS256"}, {"security.issuer.url", "file:///etc/keys"}}) {
            assertThrows(Exception.class, () -> start(c, bad[0], bad[1]).close(), bad[1]);
        }
    }

    @Test void ownTokensAndTheIssuersSideBySide() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        Compile c = new Compile(dir.resolve("both")).sources("t",
                IMPORTS + "@App @Use({TrustedIssuer.class, TokenLogin.class}) public class Main { }", IMPORTS + API,
                IMPORTS + "@Component public class Store implements UserStore {"
                        + " public Optional<User> byId(String id) { return Optional.of(User.of(id)); }"
                        + " public Optional<User> byLogin(String login) { return Optional.empty(); } }").expectSuccess();
        try (Container app = start(c)) {
            Handler h = app.get(Handler.class);
            String theirs = token("ES256", "one", pair, claims(""));
            String ours = app.get(io.github.b077as.summer.security.Tokens.class).issue(io.github.b077as.summer.security.User.of("bob")).accessToken();
            assertEquals("ann", InProcess.get("/me").header("Authorization", "Bearer " + theirs).send(h).text());
            assertEquals("bob", InProcess.get("/me").header("Authorization", "Bearer " + ours).send(h).text());
            // a token of one is never judged by the other's key
            String[] parts = ours.split("\\.");
            String forged = parts[0] + "." + b64(claims("")) + "." + parts[2];
            var refused = InProcess.get("/me").header("Authorization", "Bearer " + forged).send(h);
            assertEquals(401, refused.status());
            assertEquals(List.of("Bearer"), refused.headers().all("WWW-Authenticate"));
        }
    }

    @Test void theApplicationsOwnUsersAndTokensFromElsewhere() throws Exception {
        KeyPair pair = pair("ES256", 0);
        publish(jwk("one", pair));
        Compile c = compile("@Component public class Mine implements IssuerUsers { public Optional<User> byClaims(Map<String, Object> claims) {"
                + " return \"ann\".equals(claims.get(\"sub\")) ? Optional.of(User.of(\"local-7\", \"admin\")) : Optional.empty(); } }");
        try (Container app = start(c)) {
            Handler h = app.get(Handler.class);
            assertEquals("local-7", InProcess.get("/me").header("Authorization", "Bearer " + token("ES256", "one", pair, claims(""))).send(h).text());
            assertEquals(401, get(h, "/me", token("ES256", "one", pair, claims("").replace("\"ann\"", "\"eve\""))));
        }
    }
}
