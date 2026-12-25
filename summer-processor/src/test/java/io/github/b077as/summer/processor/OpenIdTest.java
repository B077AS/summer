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

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Logging in at a provider: the whole flow against a fake one, and every way of cheating it. */
class OpenIdTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; ";

    private HttpServer server;
    private String url;
    private KeyPair pair;
    private String nonce;
    private String challenge;
    private String sentToToken;
    private String authorization;
    /** What the provider puts in the ID token, changeable by a test. */
    private volatile UnaryOperator<String> tamper = UnaryOperator.identity();
    private volatile KeyPair signWith;
    private volatile boolean down;
    private volatile String odd;
    private final java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();

    @BeforeEach void provider() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        pair = generator.generateKeyPair();
        signWith = pair;
        server = HttpServer.start(ServerConfig.builder().host("127.0.0.1").port(0).build(), exchange -> {
            String path = exchange.request().rawPath();
            if (down) {
                asked.incrementAndGet();
                exchange.response().status(500);
                return;
            }
            if (path.equals(odd)) {
                asked.incrementAndGet();
                exchange.response().contentType("text/html").body("<h1>Back soon</h1>");
                return;
            }
            String body = switch (path) {
                case "/.well-known/openid-configuration" -> "{\"issuer\":\"" + url + "\",\"authorization_endpoint\":\"" + url
                        + "/authorize\",\"token_endpoint\":\"" + url + "/token\",\"jwks_uri\":\"" + url + "/keys\","
                        + "\"authorization_response_iss_parameter_supported\":true}";
                case "/keys" -> {
                    RSAPublicKey key = (RSAPublicKey) pair.getPublic();
                    yield "{\"keys\":[{\"kty\":\"RSA\",\"kid\":\"one\",\"n\":\"" + b64(unsigned(key.getModulus().toByteArray()))
                            + "\",\"e\":\"" + b64(key.getPublicExponent().toByteArray()) + "\"}]}";
                }
                case "/token" -> {
                    sentToToken = new String(exchange.request().body(), StandardCharsets.UTF_8);
                    authorization = exchange.request().headers().first("Authorization");
                    Map<String, String> form = query(sentToToken);
                    String expected = b64(MessageDigest.getInstance("SHA-256").digest(form.getOrDefault("code_verifier", "")
                            .getBytes(StandardCharsets.US_ASCII)));
                    if (!"good".equals(form.get("code")) || !expected.equals(challenge)) {
                        exchange.response().status(400);
                        yield "{}";
                    }
                    yield "{\"id_token\":\"" + idToken() + "\",\"access_token\":\"x\",\"token_type\":\"Bearer\"}";
                }
                default -> "{}";
            };
            exchange.response().contentType("application/json").body(body);
        });
        url = "http://127.0.0.1:" + server.port();
    }

    @AfterEach void stop() { server.close(); }

    private static byte[] unsigned(byte[] bytes) { return bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes; }

    private static String b64(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }

    private static String b64(String text) { return b64(text.getBytes(StandardCharsets.UTF_8)); }

    private static Map<String, String> query(String text) {
        Map<String, String> out = new HashMap<>();
        for (String pair : text.split("&")) {
            int at = pair.indexOf('=');
            out.put(pair.substring(0, at), URLDecoder.decode(pair.substring(at + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private String idToken() throws Exception {
        String claims = tamper.apply("{\"iss\":\"" + url + "\",\"aud\":\"shop\",\"sub\":\"42\",\"nonce\":\"" + nonce + "\",\"exp\":"
                + (System.currentTimeMillis() / 1000 + 60) + "}");
        String input = b64("{\"alg\":\"RS256\",\"kid\":\"one\",\"typ\":\"JWT\"}") + "." + b64(claims);
        var signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(signWith.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + b64(signature.sign());
    }

    private Compile compile(String use) throws Exception {
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t",
                IMPORTS + "@App @Use(" + use + ") public class Main { }",
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.id(); } }",
                IMPORTS + "@Component public class Store implements UserStore, OpenIdUsers {"
                        + " public Optional<User> byId(String id) { return Optional.of(User.of(id)); }"
                        + " public Optional<User> byLogin(String login) { return Optional.empty(); }"
                        + " public Optional<User> byIdentity(Map<String, Object> claims) {"
                        + "   return \"42\".equals(claims.get(\"sub\")) ? Optional.of(User.of(\"local-42\")) : Optional.empty(); } }")
                .expectSuccess();
    }

    private Container start(Compile c) throws Exception {
        return c.app("t.MainWiring").property("security.openid.issuer", url).property("security.openid.client-id", "shop")
                .property("security.openid.client-secret", "s3cr:t &more")
                .property("security.openid.redirect-uri", "https://shop.example/login/openid/callback").start();
    }

    @Test void aProviderThatIsDownIsNotAskedOnEveryRequest() throws Exception {
        down = true;
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 100; i++) threads.submit(() -> InProcess.get("/login/openid").send(h));
            }
            assertEquals(503, InProcess.get("/login/openid").send(h).status());
            assertEquals(1, asked.get());
        }
    }

    /** A page about maintenance, with status 200. */
    @Test void aProviderThatAnswersWithSomethingElseIsLikeOneThatIsDown() throws Exception {
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            odd = "/.well-known/openid-configuration";
            for (int i = 0; i < 3; i++) assertEquals(503, InProcess.get("/login/openid").send(h).status());
            assertEquals(1, asked.get());
        }
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            odd = "/token";
            Pending pending = begin(h, null);
            assertEquals(401, back(h, pending, answer(pending.state)).status());
        }
    }

    /** What the browser holds after being sent to the provider. */
    private record Pending(String cookie, String state) { }

    private Pending begin(Handler h, String next) {
        var away = InProcess.get("/login/openid" + (next == null ? "" : "?next=" + next)).send(h);
        assertEquals(303, away.status(), away.text());
        String location = away.header("Location");
        assertTrue(location.startsWith(url + "/authorize?"), location);
        Map<String, String> sent = query(location.substring(location.indexOf('?') + 1));
        assertEquals("code", sent.get("response_type"));
        assertEquals("S256", sent.get("code_challenge_method"));
        assertEquals("https://shop.example/login/openid/callback", sent.get("redirect_uri"));
        nonce = sent.get("nonce");
        challenge = sent.get("code_challenge");
        String cookie = away.header("Set-Cookie");
        assertTrue(cookie.startsWith("__Host-openid=") && cookie.contains("; Secure") && cookie.contains("; HttpOnly")
                && cookie.contains("; SameSite=Lax"), cookie);
        return new Pending(cookie.split(";")[0], sent.get("state"));
    }

    private InProcess.Result back(Handler h, Pending pending, String query) {
        var call = InProcess.get("/login/openid/callback?" + query);
        if (pending != null) call.header("Cookie", pending.cookie);
        return call.send(h);
    }

    private String answer(String state) { return "code=good&state=" + state + "&iss=" + URLEncoder.encode(url, StandardCharsets.UTF_8); }

    private static String session(InProcess.Result result) {
        return result.headers().all("Set-Cookie").stream().filter(c -> c.startsWith("__Host-session=")).map(c -> c.split(";")[0])
                .findFirst().orElse(null);
    }

    @Test void logsInAndGoesWhereItWasHeading() throws Exception {
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            var turned = InProcess.get("/me").header("Accept", "text/html").send(h);
            assertEquals("/login/openid?next=%2Fme", turned.header("Location"));
            Pending pending = begin(h, "%2Fme");
            var done = back(h, pending, answer(pending.state));
            assertEquals(303, done.status(), done.text());
            assertEquals("/me", done.header("Location"));
            assertTrue(done.headers().all("Set-Cookie").stream().anyMatch(c -> c.startsWith("__Host-openid=;") && c.contains("Max-Age=0")));
            assertEquals("local-42", InProcess.get("/me").header("Cookie", session(done)).send(h).text());
            // the secret goes in the header, form-encoded as RFC 6749 asks, never in the body
            assertEquals("shop:s3cr%3At+%26more", new String(Base64.getDecoder().decode(authorization.substring(6)), StandardCharsets.UTF_8));
            assertTrue(!sentToToken.contains("s3cr"), sentToToken);
            for (String next : List.of("https%3A%2F%2Fevil.example", "%2F%2Fevil.example", "%2F%5Cevil.example")) {
                Pending other = begin(h, next);
                assertEquals("/", back(h, other, answer(other.state)).header("Location"), next);
            }
        }
    }

    @Test void anAnswerThatWasNotAskedForLogsNobodyIn() throws Exception {
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            String self = "&iss=" + URLEncoder.encode(url, StandardCharsets.UTF_8);
            // each gets a login of its own that would succeed, so that only the thing wrong with it can stop it
            List<Function<Pending, InProcess.Result>> wrong = List.of(
                    p -> back(h, null, answer(p.state)),                  // no cookie: somebody else's answer
                    p -> back(h, p, "code=good" + self),
                    p -> back(h, p, "code=good&state=" + b64("guess") + self),
                    p -> back(h, p, "code=good&state=" + p.state),        // the provider promised to name itself
                    p -> back(h, p, "code=good&state=" + p.state + "&iss=https%3A%2F%2Fother.example"),
                    p -> back(h, p, "error=access_denied&state=" + p.state + self),
                    p -> back(h, p, "state=" + p.state + self),
                    p -> back(h, p, answer(p.state) + "&error=access_denied"),
                    p -> back(h, p, answer(p.state).replace("code=good", "code=bad")));
            for (int i = 0; i < wrong.size(); i++) {
                var refused = wrong.get(i).apply(begin(h, null));
                assertEquals(401, refused.status(), "case " + i);
                assertEquals(null, session(refused), "case " + i);
            }
            // the victim's browser, the attacker's answer
            Pending victim = begin(h, null);
            Pending attacker = begin(h, null);
            assertEquals(401, back(h, victim, answer(attacker.state)).status());
        }
    }

    @Test void aStrayAnswerDoesNotCancelTheLoginAndAnUnknownUserIsRefused() throws Exception {
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            Pending pending = begin(h, null);
            var stray = back(h, pending, answer("something-else"));
            assertTrue(stray.headers().all("Set-Cookie").stream().noneMatch(c -> c.startsWith("__Host-openid=")));
        }
        Compile c = new Compile(dir.resolve("banned")).sources("t", IMPORTS + "@App @Use(OpenIdLogin.class) public class Main { }",
                IMPORTS + "@Component public class Store implements UserStore, OpenIdUsers {"
                        + " public Optional<User> byId(String id) { return Optional.empty(); }"
                        + " public Optional<User> byLogin(String login) { return Optional.empty(); }"
                        + " public Optional<User> byIdentity(Map<String, Object> claims) { return Optional.of(User.of(\"gone\")); } }")
                .expectSuccess();
        try (Container app = start(c)) {
            Handler h = app.get(Handler.class);
            Pending pending = begin(h, null);
            var refused = back(h, pending, answer(pending.state));
            assertEquals(401, refused.status());
            assertEquals(null, session(refused));
        }
    }

    @Test void theIdTokenHasToBeThisOnes() throws Exception {
        try (Container app = start(compile("OpenIdLogin.class"))) {
            Handler h = app.get(Handler.class);
            Pending first = begin(h, null);
            String old = nonce;
            List<UnaryOperator<String>> wrong = List.of(
                    c -> c.replace("\"shop\"", "\"other\""), c -> c.replace("\"iss\":\"" + url, "\"iss\":\"" + url + "x"),
                    c -> c.replaceAll("\"exp\":\\d+", "\"exp\":1"), c -> c.replaceAll("\"nonce\":\"[^\"]*\",", ""),
                    c -> c.replace("\"shop\"", "[\"shop\",\"other\"]"), c -> c.replace("\"sub\"", "\"azp\":\"other\",\"sub\""),
                    c -> c.replace("\"42\"", "\"43\""));
            for (int i = 0; i < wrong.size(); i++) {
                Pending pending = begin(h, null);
                tamper = wrong.get(i);
                assertEquals(401, back(h, pending, answer(pending.state)).status(), "case " + i);
            }
            // a token made for an earlier request cannot be used for a later one
            Pending later = begin(h, null);
            String stale = old;
            tamper = c -> c.replaceAll("\"nonce\":\"[^\"]*\"", "\"nonce\":\"" + stale + "\"");
            assertEquals(401, back(h, later, answer(later.state)).status());
            tamper = UnaryOperator.identity();
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            signWith = generator.generateKeyPair();
            Pending forged = begin(h, null);
            assertEquals(401, back(h, forged, answer(forged.state)).status(), "another key");
            signWith = pair;
            Pending fine = begin(h, null);
            assertEquals(303, back(h, fine, answer(fine.state)).status());
            assertTrue(first.state != null);
        }
    }

    @Test void theRedirectAddressIsNeverTakenFromAStrangersHostHeader() throws Exception {
        Compile c = compile("OpenIdLogin.class");
        try (Container app = c.app("t.MainWiring").property("security.openid.issuer", url).property("security.openid.client-id", "shop")
                .property("security.require-https", "false").start()) {
            Handler h = app.get(Handler.class);
            var here = InProcess.get("/login/openid").from(new InetSocketAddress("127.0.0.1", 1)).header("Host", "localhost:8080").send(h);
            assertEquals("http://localhost:8080/login/openid/callback",
                    query(here.header("Location").split("\\?")[1]).get("redirect_uri"));
            var away = InProcess.get("/login/openid").from(new InetSocketAddress("192.0.2.1", 1)).header("Host", "evil.example").send(h);
            assertEquals(500, away.status());
        }
    }
}
