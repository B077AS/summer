package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.TlsInfo;
import io.github.b077as.summer.security.JdbcRateLimiter;
import io.github.b077as.summer.security.MemoryRateLimiter;
import io.github.b077as.summer.security.Passwords;
import io.github.b077as.summer.security.RateLimiter;
import io.github.b077as.summer.security.TooManyAttempts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a user does with their own sessions and password, what is recorded, and the limits an application sets itself. */
class AccountTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; ";
    private static final String FORM = "application/x-www-form-urlencoded";

    private static final String STORE = "@Component public class Accounts implements UserStore, java.util.function.Supplier<String> {"
            + " record Account(String id, String passwordHash) implements User { }"
            + " private final Map<String, Account> all = new HashMap<>(); private String moved = \"\";"
            + " public Accounts() { all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"secret\")));"
            + "                    all.put(\"bob\", new Account(\"bob\", Passwords.hash(\"secret\")));"
            + "                    all.put(\"old\", new Account(\"old\", Passwords.bcrypt(\"x\".repeat(72)))); }"
            + " public Optional<Account> byId(String id) { return Optional.ofNullable(all.get(id)); }"
            + " public Optional<Account> byLogin(String login) { return byId(login); }"
            + " public void rehashed(User user, String hash) { moved += user.id(); }"
            + " public String get() { return moved; } }";
    private static final String API = "@Controller public class Api { private final Sessions sessions;"
            + " public Api(Sessions sessions) { this.sessions = sessions; }"
            + " @Get(\"/me\") String me() { return Auth.id(); }"
            + " @Get(\"/admin\") @Allow(\"admin\") String admin() { return \"admin\"; }"
            + " @Get(\"/own/{who}\") String own(String who) { Auth.require(\"nobody\"); return who; }"
            + " @Get(\"/broken\") String broken() { throw new IllegalStateException(\"the database password is hunter2\"); }"
            + " @Get(\"/sessions\") List<Sessions.Active> list() { return sessions.list(); }"
            + " @Post(\"/sessions/end\") String end(String id) { return String.valueOf(sessions.end(id)); }"
            + " @Post(\"/sessions/others\") String others() { sessions.logoutOthers(); return \"done\"; }"
            + " @Post(\"/confirm\") String confirm(String password) { return String.valueOf(sessions.confirmPassword(password)); } }";
    private static final String LOG = "@Component public class Log implements java.util.function.Supplier<String> {"
            + " private final StringBuilder seen = new StringBuilder();"
            + " @On public synchronized void on(SecurityEvent e) { seen.append(e).append('\\n'); }"
            + " public synchronized String get() { return seen.toString(); } }";

    private Compile compiled;

    private Container start(String... properties) throws Exception {
        compiled = new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t",
                IMPORTS + "@App @Use(FormLogin.class) public class Main { }", IMPORTS + STORE, IMPORTS + API, IMPORTS + LOG)
                .expectSuccess();
        var app = compiled.app("t.MainWiring");
        for (int i = 0; i < properties.length; i += 2) app.property(properties[i], properties[i + 1]);
        return app.start();
    }

    private static InProcess.Result login(Handler h, String user, String password) {
        return InProcess.post("/login").header("Content-Type", FORM).body("login=" + user + "&password=" + password).send(h);
    }

    private static String cookie(InProcess.Result result) {
        assertEquals(204, result.status(), result.text());
        return result.header("Set-Cookie").split(";")[0];
    }

    private static int me(Handler h, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(h).status(); }

    private static InProcess.Result post(Handler h, String path, String cookie) {
        return InProcess.post(path).header("Cookie", cookie).send(h);
    }

    private static List<String> ids(Handler h, String cookie) {
        var list = InProcess.get("/sessions").header("Cookie", cookie).send(h);
        assertEquals(200, list.status(), list.text());
        return Pattern.compile("\"id\":\"([^\"]+)\"").matcher(list.text()).results().map(m -> m.group(1)).toList();
    }

    private static String urlSafe(String id) { return id.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D"); }

    @Test void aUserSeesAndEndsTheirOwnSessionsOnly() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String phone = cookie(login(h, "ann", "secret"));
            Thread.sleep(20);
            String laptop = cookie(login(h, "ann", "secret"));
            String bob = cookie(login(h, "bob", "secret"));
            List<String> ids = ids(h, laptop);
            assertEquals(2, ids.size());
            // bob knows an id of ann's: it is not his to end
            assertEquals("false", post(h, "/sessions/end?id=" + urlSafe(ids.get(1)), bob).text());
            assertEquals(200, me(h, phone));
            assertEquals("true", post(h, "/sessions/end?id=" + urlSafe(ids.get(1)), laptop).text());
            assertEquals(401, me(h, phone));
            assertEquals(401, me(h, "__Host-session=" + ids.get(0)), "an id is not a cookie");

            String tablet = cookie(login(h, "ann", "secret"));
            var others = post(h, "/sessions/others", laptop);
            String renewed = others.header("Set-Cookie").split(";")[0];
            assertEquals(401, me(h, tablet));
            assertEquals(401, me(h, laptop));
            assertEquals(200, me(h, renewed));
            assertEquals(200, me(h, bob));
            var out = post(h, "/logout", renewed);
            assertEquals("\"cache\", \"storage\"", out.header("Clear-Site-Data"));
            assertEquals(401, InProcess.get("/sessions").header("Cookie", renewed).send(h).status());
        }
    }

    @Test void everybodyCanBeLoggedOutAtOnce() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String ann = cookie(login(h, "ann", "secret"));
            String bob = cookie(login(h, "bob", "secret"));
            app.get(io.github.b077as.summer.security.Users.class).logoutEveryone();
            assertEquals(401, me(h, ann));
            assertEquals(401, me(h, bob));
        }
    }

    @Test void thePasswordIsAskedAgainWithTheSameLimitsOnGuessing() throws Exception {
        try (Container app = start("security.login.attempts", "3")) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals("true", post(h, "/confirm?password=secret", cookie).text());
            for (int i = 0; i < 3; i++) assertEquals("false", post(h, "/confirm?password=no", cookie).text());
            assertEquals(429, post(h, "/confirm?password=secret", cookie).status(), "a stolen session cannot guess for ever");
            assertEquals(403, InProcess.post("/confirm?password=secret").header("Cookie", cookie).header("Sec-Fetch-Site", "cross-site")
                    .send(h).status());
        }
    }

    @Test void aStrangerCannotUseUpTheTriesOfAConfirmation() throws Exception {
        try (Container app = start("security.login.attempts", "1", "security.require-https", "false")) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (int i = 0; i < 25; i++) {
                InProcess.post("/login").from(new java.net.InetSocketAddress("198.51.100." + i, 1)).header("Content-Type", FORM)
                        .body("login=confirm:ann&password=x").send(h);
            }
            assertEquals("true", post(h, "/confirm?password=secret", cookie).text());
        }
    }

    @Test void whatBcryptCutOffNeverBecomesThePassword() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            cookie(login(h, "old", "x".repeat(72) + "a-typo"));
            assertEquals("", compiled.value(app, "t.Accounts"), "nothing was saved");
            cookie(login(h, "old", "x".repeat(72)));
            assertEquals("old", compiled.value(app, "t.Accounts"));
        }
    }

    @Test void refusalsAreRecordedAndSoAreRolesThatDoNotFit() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(403, InProcess.get("/admin").header("Cookie", cookie).send(h).status());
            String seen = String.valueOf(compiled.value(app, "t.Log"));
            assertTrue(seen.contains("Denied[userId=ann, method=route, path=/admin]"), seen);
        }
    }

    @Test void refusalsFromTheApplicationItselfAreRecordedToo() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(403, InProcess.get("/own/7").header("Cookie", cookie).send(h).status());
            assertTrue(String.valueOf(compiled.value(app, "t.Log")).contains("path=/own/7]"));
        }
    }

    /** ASVS 16.5.1 and 3.4.4: errors, refusals and missing pages say nothing and keep their headers. */
    @Test void errorsSayNothingAndAreStillProtected() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            var broken = InProcess.get("/broken").header("Cookie", cookie).send(h);
            assertEquals(500, broken.status());
            assertEquals("{\"status\":500,\"detail\":\"something went wrong\"}", broken.text());
            assertEquals("nosniff", broken.header("X-Content-Type-Options"));
            for (var refused : List.of(InProcess.get("/me").send(h), InProcess.get("/nowhere").header("Cookie", cookie).send(h),
                    InProcess.get("/admin").header("Cookie", cookie).send(h))) {
                assertEquals("nosniff", refused.header("X-Content-Type-Options"), String.valueOf(refused.status()));
                assertEquals("DENY", refused.header("X-Frame-Options"));
            }
        }
    }

    @Test void aPrivateFileIsNotForASharedCache() throws Exception {
        Path pages = java.nio.file.Files.createDirectories(dir.resolve("static").resolve("private"));
        java.nio.file.Files.writeString(pages.resolve("report.txt"), "figures");
        try (Container app = start("web.static.dir", pages.getParent().toString(), "web.static.cache-control", "max-age=3600")) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            var file = InProcess.get("/private/report.txt").header("Cookie", cookie).send(h);
            assertEquals(200, file.status(), file.text());
            assertEquals("private, max-age=3600", file.header("Cache-Control"));
        }
    }

    /** Keys arrive without their hyphens: every hyphenated web.* setting used to stop the application. */
    @Test void hyphenatedWebSettingsAreRead() throws Exception {
        try (Container app = start("web.cors.max-age", "5", "web.cors.origins", "https://a.example", "web.compression.min-size", "1",
                "web.multipart.max-parts", "3")) {
            var preflight = InProcess.request(io.github.b077as.summer.http.Method.OPTIONS, "/me").header("Origin", "https://a.example")
                    .header("Access-Control-Request-Method", "GET").send(app.get(Handler.class));
            assertEquals("5", preflight.header("Access-Control-Max-Age"));
        }
    }

    @Test void headersForHttpsAndForAnswersToSomebody() throws Exception {
        try (Container app = start("web.forwarded.trusted", "10.0.0.1")) {
            Handler h = app.get(Handler.class);
            var tls = new TlsInfo("TLSv1.3", "TLS_AES_128_GCM_SHA256", "http/1.1", "here", List.of());
            var page = InProcess.get("/me").tls(tls).send(h);
            assertEquals("max-age=31536000; includeSubDomains", page.header("Strict-Transport-Security"));
            assertEquals("nosniff", page.header("X-Content-Type-Options"));
            assertEquals("strict-origin-when-cross-origin", page.header("Referrer-Policy"));
            var proxied = InProcess.get("/me").from(new java.net.InetSocketAddress("10.0.0.1", 1)).header("X-Forwarded-Proto", "https").send(h);
            assertEquals("max-age=31536000; includeSubDomains", proxied.header("Strict-Transport-Security"));
            assertEquals(null, InProcess.get("/me").send(h).header("Strict-Transport-Security"));
        }
    }

    @Test void weakPasswords() {
        assertTrue(Passwords.weakness("short1!").isPresent());
        for (String common : List.of("password", "PassWord", "12345678", "qwertyuiop", "iloveyou1")) {
            assertEquals("this password is too common", Passwords.weakness(common).orElse(null), common);
        }
        assertTrue(Passwords.weakness("acmeshop-rules-2026", "AcmeShop").isPresent());
        assertTrue(Passwords.weakness("x".repeat(2000)).isPresent());
        assertTrue(Passwords.weakness("vexing otter paints nine gazebos", "AcmeShop", null, "ann").isEmpty());
    }

    @Test void anApplicationsOwnLimits() throws Exception {
        String url = TestDb.fresh();
        for (RateLimiter[] instances : List.of(new RateLimiter[]{new MemoryRateLimiter()},
                new RateLimiter[]{new JdbcRateLimiter(TestDb.at(url), true), new JdbcRateLimiter(TestDb.at(url), true)})) {
            // opening the database can take longer than the quarter of a second after which one try is given back
            for (RateLimiter one : instances) one.check("warm-up", 4, Duration.ofSeconds(1));
            for (int i = 0; i < 4; i++) instances[i % instances.length].check("register:1", 4, Duration.ofSeconds(1));
            var full = assertThrows(TooManyAttempts.class, () -> instances[0].check("register:1", 4, Duration.ofSeconds(1)));
            assertTrue(full.retrySeconds() >= 1);
            instances[0].check("register:2", 4, Duration.ofSeconds(1));
            Thread.sleep(1100);
            instances[0].check("register:1", 4, Duration.ofSeconds(1));
        }
    }
}
