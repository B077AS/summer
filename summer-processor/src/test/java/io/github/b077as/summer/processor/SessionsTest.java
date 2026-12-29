package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.security.JdbcLoginAttempts;
import io.github.b077as.summer.security.LoginAttempts;
import io.github.b077as.summer.security.MemoryLoginAttempts;
import io.github.b077as.summer.security.Passwords;
import io.github.b077as.summer.security.SecurityGuard;
import io.github.b077as.summer.security.Sessions;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Logins, sessions, requests forged from other sites, guessing, and who a socket belongs to. */
class SessionsTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.http.*; import io.github.b077as.summer.stomp.*; import io.github.b077as.summer.starter.*; ";

    private static final String ACCOUNT = "public record Account(String id, String passwordHash, Set<String> roles) implements User {"
            + " public Account(String id, String passwordHash) { this(id, passwordHash, Set.of()); } }";

    /** ann has an argon2id hash, bob a bcrypt one; both have the password "secret". It counts lookups by id. */
    private static final String STORE = "@Component public class Accounts implements UserStore, java.util.function.Supplier<String>, java.util.function.Consumer<String> {"
            + " private final Map<String, Account> all = new HashMap<>(); private int reads; private String moved = \"\";"
            + " public Accounts() { all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"secret\")));"
            + "                    all.put(\"bob\", new Account(\"bob\", Passwords.bcrypt(\"secret\"))); }"
            + " public synchronized Optional<Account> byId(String id) { reads++; return Optional.ofNullable(all.get(id)); }"
            + " public Optional<Account> byLogin(String login) { return Optional.ofNullable(all.get(login)); }"
            + " public void rehashed(User user, String hash) { moved += user.id() + \":\" + hash.substring(0, 9) + \";\"; }"
            + " public synchronized void accept(String role) { all.put(\"ann\", new Account(\"ann\", all.get(\"ann\").passwordHash(), Set.of(role))); }"
            + " public String get() { return reads + \" \" + moved; } }";

    private static final String API = "@Controller public class Api {"
            + " @Get(\"/me\") String me() { return Auth.user(Account.class).id(); }"
            + " @Post(\"/change\") String change() { return \"changed\"; }"
            + " @Get(\"/open\") @Public String open() { return \"open\"; } }";

    private Compile compile(String use, String... sources) throws Exception {
        String[] all = new String[sources.length + 3];
        all[0] = IMPORTS + "@App @Use(" + use + ") public class Main { }";
        all[1] = IMPORTS + ACCOUNT;
        all[2] = IMPORTS + STORE;
        for (int i = 0; i < sources.length; i++) all[i + 3] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all).expectSuccess();
    }

    private static InProcess.Result login(Handler h, String user, String password, String... headers) {
        InProcess.Call call = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=" + user + "&password=" + password);
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(h);
    }

    private static String cookie(InProcess.Result result) {
        assertEquals(204, result.status(), result.text());
        return result.header("Set-Cookie").split(";")[0];
    }

    private static InProcess.Result me(Handler h, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(h); }

    @Test void loggingInAndOut() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var wrong = login(h, "ann", "nope");
            var nobody = login(h, "eve", "secret");
            assertEquals(401, wrong.status());
            assertEquals(wrong.status(), nobody.status());
            assertEquals(wrong.text(), nobody.text());
            var in = login(h, "ann", "secret");
            String set = in.header("Set-Cookie");
            assertTrue(set.startsWith("__Host-session=") && set.contains("; Path=/") && set.contains("; Secure")
                    && set.contains("; HttpOnly") && set.contains("; SameSite=Lax") && !set.contains("Domain"), set);
            String cookie = cookie(in);
            assertEquals("ann", me(h, cookie).text());
            assertEquals("no-store", me(h, cookie).header("Cache-Control"));
            assertEquals(401, me(h, "__Host-session=made-up").status());
            // logging in again gives a new cookie and ends the one presented
            String second = cookie(login(h, "ann", "secret", "Cookie", cookie));
            assertNotEquals(cookie, second);
            assertEquals(401, me(h, cookie).status());
            var out = InProcess.post("/logout").header("Cookie", second).send(h);
            assertEquals(204, out.status());
            assertTrue(out.header("Set-Cookie").contains("Max-Age=0"));
            assertEquals(401, me(h, second).status());
            assertEquals(List.of("GET /open", "POST /login", "POST /login/code", "POST /logout"), app.get(SecurityGuard.class).publicRoutes());
        }
    }

    /** As the page about login shows it. */
    @Test void anApplicationCanWriteItsOwnLogin() throws Exception {
        String own = "@Controller(\"/sign-in\") public class SignIn { private final Sessions sessions; SignIn(Sessions sessions) { this.sessions = sessions; }"
                + " @Get String page() { return \"the page\"; }"
                + " @Post @Public io.github.b077as.summer.pages.Redirect signIn(Form form) {"
                + " try { sessions.login(form.field(\"email\").orElse(\"\"), form.field(\"password\").orElse(\"\")); }"
                + " catch (Unauthorized e) { return new io.github.b077as.summer.pages.Redirect(\"/sign-in?error\"); }"
                + " return new io.github.b077as.summer.pages.Redirect(\"/welcome\"); } }";
        String link = "@Controller(\"/link\") public class Link { private final Sessions sessions; Link(Sessions sessions) { this.sessions = sessions; }"
                + " @Post @Public void go() { sessions.start(new Account(\"bob\", null)); } }";
        Compile c = compile("{FormLogin.class, io.github.b077as.summer.pages.Pages.class}", API, own, link);
        try (Container app = c.app("t.MainWiring").property("security.login.page", "/sign-in").property("security.login.attempts", "3").start()) {
            Handler h = app.get(Handler.class);
            var stranger = InProcess.get("/me").header("Accept", "text/html").send(h);
            assertEquals("303 /sign-in?next=%2Fme", stranger.status() + " " + stranger.header("Location"));
            assertEquals("the page", InProcess.get("/sign-in?next=%2Fme").send(h).text());
            var in = signIn(h, "secret");
            assertEquals("303 /welcome", in.status() + " " + in.header("Location"));
            assertEquals("ann", me(h, in.header("Set-Cookie").split(";")[0]).text());
            assertEquals(403, signIn(h, "secret", "Sec-Fetch-Site", "cross-site").status());
            for (int i = 0; i < 3; i++) assertEquals("/sign-in?error", signIn(h, "wrong").header("Location"));
            assertEquals(429, signIn(h, "wrong").status(), "guessing is limited there too");
            var linked = InProcess.post("/link").send(h);
            assertEquals("bob", me(h, linked.header("Set-Cookie").split(";")[0]).text());
        }
    }

    private static InProcess.Result signIn(Handler h, String password, String... headers) {
        InProcess.Call call = InProcess.post("/sign-in").header("Content-Type", "application/x-www-form-urlencoded").body("email=ann&password=" + password);
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(h);
    }

    @Test void aBcryptAccountLogsInAndIsOfferedANewHash() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            cookie(login(h, "bob", "secret"));
            assertTrue(((String) c.value(app, "t.Accounts")).endsWith(" bob:$argon2id;"));
        }
    }

    @Test void anotherSiteCannotActForTheUser() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.trusted-origins", "https://friend.example").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (String[] headers : new String[][]{{"Sec-Fetch-Site", "cross-site"}, {"Sec-Fetch-Site", "same-site"},
                    {"Origin", "https://evil.example"}, {"Origin", "null"}}) {
                var call = InProcess.post("/change").header("Cookie", cookie).header("Host", "here.example").header(headers[0], headers[1]);
                assertEquals(403, call.send(h).status(), headers[1]);
                assertEquals(403, login(h, "ann", "secret", headers[0], headers[1], "Host", "here.example").status(), headers[1]);
            }
            for (String[] headers : new String[][]{{"Sec-Fetch-Site", "same-origin"}, {"Sec-Fetch-Site", "none"},
                    {"Origin", "https://here.example"}, {"Origin", "https://friend.example"}, {"X-None", "a client that is no browser"}}) {
                var call = InProcess.post("/change").header("Cookie", cookie).header("Host", "here.example").header(headers[0], headers[1]);
                assertEquals(200, call.send(h).status(), headers[1]);
            }
        }
    }

    @Test void aSiteWhoseScriptsBringCookiesMayActForTheUser() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("web.cors.origins", "https://front.example")
                .property("web.cors.credentials", "true").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret", "Origin", "https://front.example", "Sec-Fetch-Site", "same-site"));
            assertEquals(200, InProcess.post("/change").header("Cookie", cookie).header("Origin", "https://front.example")
                    .header("Sec-Fetch-Site", "cross-site").send(h).status());
            assertEquals(403, InProcess.post("/change").header("Cookie", cookie).header("Origin", "https://other.example")
                    .header("Sec-Fetch-Site", "same-site").send(h).status());
        }
        // without credentials, being named for CORS says nothing about acting for somebody
        try (Container app = compile("FormLogin.class", API).app("t.MainWiring").property("web.cors.origins", "https://front.example").start()) {
            assertEquals(403, login(app.get(Handler.class), "ann", "secret", "Origin", "https://front.example", "Sec-Fetch-Site", "same-site").status());
        }
    }

    @Test void aFrontEndIsPublicAndTheApplicationBehindItIsNot() throws Exception {
        java.nio.file.Path site = java.nio.file.Files.createDirectories(dir.resolve("dist"));
        java.nio.file.Files.createDirectories(site.resolve("assets/admin"));
        java.nio.file.Files.writeString(site.resolve("index.html"), "the page");
        java.nio.file.Files.writeString(site.resolve("assets/app.js"), "1");
        java.nio.file.Files.writeString(site.resolve("assets/admin/secret.js"), "2");
        Compile c = compile("FormLogin.class", API, "@Component public class Closed implements SecurityRules {"
                + " public void rules(Rules r) { r.group(\"/admin/**\"); r.group(\"/assets/admin/**\").role(\"admin\"); } }");
        try (Container app = c.app("t.MainWiring").property("web.static.dir", site.toString()).property("web.spa", "true").start()) {
            Handler h = app.get(Handler.class);
            for (String path : java.util.List.of("/", "/users/5", "/login", "/index.html")) {
                var page = InProcess.get(path).header("Accept", "text/html").send(h);
                assertEquals("the page", page.text(), path);
            }
            assertEquals("public, max-age=31536000, immutable", InProcess.get("/assets/app.js").send(h).header("Cache-Control"));
            assertEquals(401, InProcess.get("/me").send(h).status());
            assertEquals(401, InProcess.get("/nothing").send(h).status(), "a program learns no more than before");
            assertEquals(401, InProcess.get("/admin/x").send(h).status());
            assertEquals(303, InProcess.get("/admin/x").header("Accept", "text/html").send(h).status());
            assertEquals(401, InProcess.get("/assets/admin/secret.js").send(h).status());
            assertEquals(401, InProcess.get("/ASSETS/Admin/secret.js").send(h).status());
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(403, InProcess.get("/assets/admin/secret.js").header("Cookie", cookie).send(h).status());
            assertEquals("the page", InProcess.get("/admin/x").header("Accept", "text/html").header("Cookie", cookie).send(h).text());
        }
    }

    @Test void aFileThatOnlySomeMayReadIsNotForASharedCache() throws Exception {
        java.nio.file.Path site = java.nio.file.Files.createDirectories(dir.resolve("dist/assets"));
        java.nio.file.Files.writeString(site.resolve("app.js"), "1");
        for (String copy : List.of("app.js.gz", "app.js.br")) java.nio.file.Files.writeString(site.resolve(copy), "packed");
        Compile c = compile("FormLogin.class", API, "@Component public class Closed implements SecurityRules {"
                + " public void rules(Rules r) { r.group(\"/assets/app.js\"); } }");
        try (Container app = c.app("t.MainWiring").property("web.static.dir", site.getParent().toString()).property("web.spa", "true").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, InProcess.get("/assets/app.js").send(h).status());
            // the rule names the file, and its compressed copies are the same file
            for (String copy : List.of("/assets/app.js.gz", "/assets/app.js.br", "/ASSETS/App.js.GZ")) {
                int status = InProcess.get(copy).send(h).status();
                assertTrue(status == 401 || status == 404, copy + " " + status);     // 404 where names have one case
            }
            assertEquals("private, max-age=31536000, immutable",
                    InProcess.get("/assets/app.js").header("Cookie", cookie(login(h, "ann", "secret"))).send(h).header("Cache-Control"));
            assertEquals("private, max-age=31536000, immutable",
                    InProcess.get("/assets/app.js.gz").header("Cookie", cookie(login(h, "ann", "secret"))).send(h).header("Cache-Control"));
        }
    }

    @Test void theRedirectAfterLoginStaysHere() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "100").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("/a/b?x=1", redirect(h, "%2Fa%2Fb%3Fx%3D1"));
            for (String next : List.of("https%3A%2F%2Fevil.example", "%2F%2Fevil.example", "%2F%5Cevil.example", "%2F%09%2Fevil.example",
                    "%2Fa%0D%0ASet-Cookie%3Ax", "evil", "javascript%3Aalert(1)")) {
                assertEquals("/", redirect(h, next), next);
            }
            assertEquals("/login?error", login(h, "ann", "no", "Accept", "text/html").header("Location"));
        }
    }

    private static String redirect(Handler h, String next) {
        var result = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "text/html")
                .body("login=ann&password=secret&next=" + next).send(h);
        assertEquals(303, result.status(), next);
        return result.header("Location");
    }

    @Test void guessingStopsAfterAFewTries() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "3").property("security.require-https", "false").start()) {
            Handler h = app.get(Handler.class);
            var here = new InetSocketAddress("192.0.2.1", 5000);
            var elsewhere = new InetSocketAddress("192.0.2.2", 5000);
            for (int i = 0; i < 3; i++) assertEquals(401, attempt(h, here, "ann", "no").status());
            var blocked = attempt(h, here, "ann", "secret");
            assertEquals(429, blocked.status());
            assertTrue(Long.parseLong(blocked.header("Retry-After")) > 0);
            assertEquals(429, attempt(h, here, "ANN", "secret").status());
            assertEquals(204, attempt(h, elsewhere, "ann", "secret").status(), "the owner is not locked out from elsewhere");
        }
    }

    private static InProcess.Result attempt(Handler h, InetSocketAddress from, String user, String password) {
        return InProcess.post("/login").from(from).header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=" + user + "&password=" + password).send(h);
    }

    @Test void sessionsEnd() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.session.idle", "300ms").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(200, me(h, cookie).status());
            Thread.sleep(600);
            assertEquals(401, me(h, cookie).status());
        }
        try (Container app = c.app("t.MainWiring").property("security.session.lifetime", "300ms").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            Thread.sleep(600);
            assertEquals(401, me(h, cookie).status());
        }
    }

    @Test void theUserIsReadFreshUnlessACacheIsAskedFor() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (int i = 0; i < 3; i++) me(h, cookie);
            InProcess.get("/open").header("Cookie", cookie).send(h);
            assertEquals("4 ", c.value(app, "t.Accounts"), "one at login, one for each request that asks, none for the public one");
        }
        try (Container app = c.app("t.MainWiring").property("security.users.cache", "1h").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            for (int i = 0; i < 3; i++) me(h, cookie);
            assertEquals("2 ", c.value(app, "t.Accounts"), "one at login, one for all of them");
            app.get(Sessions.class).forget("ann");
            me(h, cookie);
            assertEquals("3 ", c.value(app, "t.Accounts"));
            app.get(Sessions.class).logoutAll("ann");
            assertEquals(401, me(h, cookie).status());
        }
    }

    @Test void headersAreSetAndARouteCanReplaceThem() throws Exception {
        Compile c = compile("FormLogin.class", API, "@Controller public class Framed {"
                + " @Get(\"/framed\") @Public void framed(Response r) { r.setHeader(\"X-Frame-Options\", \"SAMEORIGIN\"); r.body(\"\"); } }");
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var open = InProcess.get("/open").send(h);
            assertEquals("nosniff", open.header("X-Content-Type-Options"));
            assertEquals("DENY", open.header("X-Frame-Options"));
            assertEquals("DENY", InProcess.get("/me").send(h).header("X-Frame-Options"), "on refusals too");
            assertEquals("SAMEORIGIN", InProcess.get("/framed").send(h).header("X-Frame-Options"));
        }
    }

    @Test void aBrowserIsSentToTheLoginPageAndBack() throws Exception {
        Compile c = compile("FormLogin.class", API, "@Controller public class Pages { @Get(\"/login\") String page() { return \"form\"; } }");
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var away = InProcess.get("/me?a=b").header("Accept", "text/html").send(h);
            assertEquals(303, away.status());
            assertEquals("/login?next=%2Fme%3Fa%3Db", away.header("Location"));
            assertEquals(401, InProcess.get("/me").header("Accept", "application/json").send(h).status());
            assertEquals("form", InProcess.get("/login?next=%2Fme").send(h).text());
            var back = InProcess.post("/login?next=%2Fme").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "text/html").body("login=ann&password=secret").send(h);
            assertEquals("/me", back.header("Location"));
            var wrong = InProcess.post("/login?next=%2Fme").header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Accept", "text/html").body("login=ann&password=no").send(h);
            assertEquals("/login?error&next=%2Fme", wrong.header("Location"));
        }
    }

    @Test void anUnknownLoginTakesAsLongAsAWrongPassword() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "100").start()) {
            Handler h = app.get(Handler.class);
            long bcrypt = 0;
            long unknown = 0;
            login(h, "bob", "no");   // the slower kind of hash has now been seen
            for (int i = 0; i < 3; i++) {
                long started = System.nanoTime();
                assertEquals(401, login(h, "bob", "no").status());
                long middle = System.nanoTime();
                assertEquals(401, login(h, "eve" + i, "no").status());
                bcrypt += middle - started;
                unknown += System.nanoTime() - middle;
            }
            assertTrue(unknown > bcrypt * 0.7 && unknown < bcrypt * 1.5, "bcrypt " + bcrypt / 3_000_000 + " ms, unknown " + unknown / 3_000_000 + " ms");
        }
    }

    @Test void whatIsTooLongIsNeitherKeptNorHashedAndAnIpv6NetworkCountsAsOne() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "3").property("security.require-https", "false").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, login(h, "a".repeat(10_000), "x").status());
            for (int i = 1; i <= 3; i++) assertEquals(401, attempt(h, new InetSocketAddress("2001:db8::" + i, 1), "ann", "no").status());
            assertEquals(429, attempt(h, new InetSocketAddress("2001:db8::ffff", 1), "ann", "secret").status());
            assertEquals(204, attempt(h, new InetSocketAddress("2001:db8:0:1::1", 1), "ann", "secret").status());
        }
    }

    @Test void oneAccountCannotCrowdOutTheOthers() {
        var store = new io.github.b077as.summer.security.MemorySessionStore(50);
        store.put("victim", new io.github.b077as.summer.security.SessionStore.Session("v", 0, 0));
        for (int i = 0; i < 200; i++) store.put("k" + i, new io.github.b077as.summer.security.SessionStore.Session("greedy", i, i));
        assertTrue(store.get("victim") != null && store.get("k199") != null && store.get("k0") == null);
        store.remove("k199");
        store.touch("k199", 5);
        assertTrue(store.get("k199") == null, "a session that was logged out must not come back");
    }

    @Test void anEventStreamAndASocketEndWithTheirSession() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class}", API,
                "@Controller public class Ticks { @Get(\"/ticks\") void ticks(Response r) {"
                        + " r.events(e -> { while (true) { e.send(Auth.id()); Thread.sleep(50); } }); } }",
                "@Socket(\"/who\") public class Who implements SocketHandler { }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").property("security.socket.recheck", "100ms")
                .property("security.session.lifetime", "1s").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var silent = new Listener();
            connect(port, "/who", cookie, silent);
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ticks")).header("Cookie", cookie).build();
            var stream = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofLines());
            List<String> lines = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return stream.body().filter(l -> !l.isEmpty()).toList();
                } catch (java.io.UncheckedIOException cutOff) {
                    return List.of("data: ann");
                }
            }).get(10, TimeUnit.SECONDS);
            assertTrue(!lines.isEmpty() && lines.getFirst().equals("data: ann"), lines.toString());
            assertEquals("closed 1008", silent.next(), "nothing was sent either way, and the session ran out");
        }
    }

    /** Two instances of one application, each with its own user list, sharing the database. */
    private static final String DATABASE = "@io.github.b077as.summer.core.Module public class Database {"
            + " @io.github.b077as.summer.core.Provide javax.sql.DataSource source(@io.github.b077as.summer.core.Config(\"db.url\") String url) {"
            + " return io.github.b077as.summer.processor.TestDb.at(url); } }";

    @Test void instancesShareLoginsLogoutsAndChanges() throws Exception {
        Compile c = compile("{FormLogin.class, Database.class}", API, DATABASE);
        String url = TestDb.fresh();
        try (Container one = c.app("t.MainWiring").property("db.url", url).property("security.store", "database").property("security.users.cache", "1h").start();
             Container two = c.app("t.MainWiring").property("db.url", url).property("security.store", "database").property("security.users.cache", "1h").start()) {
            Handler a = one.get(Handler.class);
            Handler b = two.get(Handler.class);
            String cookie = cookie(login(a, "ann", "secret"));
            assertEquals("ann", me(b, cookie).text(), "logged in on one, known on the other");
            me(b, cookie);
            assertEquals("1 ", c.value(two, "t.Accounts"));
            one.get(Sessions.class).forget("ann");
            me(b, cookie);
            me(b, cookie);
            assertEquals("2 ", c.value(two, "t.Accounts"), "a change on one empties the cache of the other, once");
            InProcess.post("/logout").header("Cookie", cookie).send(a);
            assertEquals(401, me(b, cookie).status());
            String other = cookie(login(a, "ann", "secret"));
            two.get(Sessions.class).logoutAll("ann");
            assertEquals(401, me(a, other).status());
        }
    }

    @Test void parallelGuessesOnSeveralInstancesStopAtTheLimit() throws Exception {
        String url = TestDb.fresh();
        var one = new JdbcLoginAttempts(TestDb.at(url), 5, true);
        var two = new JdbcLoginAttempts(TestDb.at(url), 5, true);
        var allowed = new java.util.concurrent.atomic.AtomicInteger();
        try (var threads = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                var attempts = i % 2 == 0 ? one : two;
                threads.submit(() -> {
                    if (attempts.attempt("ann", "192.0.2.1", null) == 0) allowed.incrementAndGet();
                });
            }
        }
        assertEquals(5, allowed.get());
    }

    @Test void strangersCannotLockOutABrowserThatHasLoggedIn() {
        String url = TestDb.fresh();
        for (LoginAttempts attempts : List.of(new MemoryLoginAttempts(2), new JdbcLoginAttempts(TestDb.at(url), 2, true))) {
            String name = attempts.getClass().getSimpleName();
            assertEquals(0, attempts.attempt("ann", "192.0.2.1", "mine"), name);
            attempts.succeeded("ann", "192.0.2.1", "mine");
            for (int i = 0; i < 40; i++) assertEquals(0, attempts.attempt("ann", "198.51.100." + i, null), name);
            assertTrue(attempts.attempt("ann", "203.0.113.1", null) > 0, name + ": a new browser waits");
            assertTrue(attempts.attempt("ann", "203.0.113.1", "made-up") > 0, name + ": an unknown cookie buys nothing");
            assertEquals(0, attempts.attempt("ann", "203.0.113.1", "mine"), name);
            assertEquals(0, attempts.attempt("ann", "203.0.113.2", "mine"), name);
            assertTrue(attempts.attempt("ann", "203.0.113.3", "mine") > 0, name + ": a stolen cookie has its own limit");
            for (int i = 0; i < 2; i++) attempts.attempt("bob", "192.0.2.9", "mine");
            assertTrue(attempts.attempt("bob", "192.0.2.9", "mine") > 0, name + ": trusted for ann, not for bob");
        }
    }

    @Test void otherSpellingsOfALoginShareItsLimit() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "3").start()) {
            Handler h = app.get(Handler.class);
            for (String spelling : List.of("%C3%A0nn", "a%C3%B1n", "ANN")) assertEquals(401, login(h, spelling, "no").status());
            assertEquals(429, login(h, "an%C5%84", "no").status());
            assertEquals(429, login(h, "ann", "secret").status());
            assertEquals(401, login(h, "eve", "no").status());
        }
    }

    /** MySQL's usual collation finds "ann1" for the digit one of any script, and for letters no list of ours would be sure to have. */
    @Test void spellingsThatOnlyTheDatabaseTakesForOneShareALimitToo() throws Exception {
        Compile c = new Compile(dir.resolve("digits")).sources("t", IMPORTS + "@App @Use(FormLogin.class) public class Main { }", IMPORTS + ACCOUNT,
                IMPORTS + "@Component public class Accounts implements UserStore { private final Account it = new Account(\"7\", Passwords.hash(\"secret\"));"
                        + " public Optional<Account> byId(String id) { return Optional.of(it); }"
                        + " public Optional<Account> byLogin(String login) { return login.length() == 4 && login.startsWith(\"ann\")"
                        + "   && Character.digit(login.charAt(3), 10) == 1 ? Optional.of(it) : Optional.empty(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "3").start()) {
            Handler h = app.get(Handler.class);
            String[] ones = {"\u0661", "\u06f1", "\u07c1", "\u0967", "\u09e7"};
            for (int i = 0; i < 3; i++) assertEquals(401, login(h, "ann" + java.net.URLEncoder.encode(ones[i], java.nio.charset.StandardCharsets.UTF_8), "no").status());
            for (int i = 3; i < 5; i++) {
                assertEquals(401, login(h, "ann" + java.net.URLEncoder.encode(ones[i], java.nio.charset.StandardCharsets.UTF_8), "secret").status(), "three guesses were had");
            }
            assertEquals(204, login(h, "ann1", "secret").status());
        }
    }

    @Test void whoIsLockedOutAddsNoRows() throws Exception {
        String url = TestDb.fresh();
        var attempts = new JdbcLoginAttempts(TestDb.at(url), 5, true);
        for (int i = 0; i < 20; i++) assertEquals(0, attempts.attempt("user" + i, "192.0.2.1", null));
        long before = rows(url);
        for (int i = 20; i < 200; i++) assertTrue(attempts.attempt("user" + i, "192.0.2.1", null) > 0);
        assertEquals(before, rows(url));
    }

    private static long rows(String url) throws Exception {
        try (var c = TestDb.at(url).getConnection(); var r = c.createStatement().executeQuery("SELECT COUNT(*) FROM summer_login_counts")) {
            r.next();
            return r.getLong(1);
        }
    }

    @Test void theDeviceCookieIsSetAtLoginAndKept() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.attempts", "2").property("security.require-https", "false").start()) {
            Handler h = app.get(Handler.class);
            String set = login(h, "ann", "secret").headers().all("Set-Cookie").get(1);
            assertTrue(set.startsWith("__Host-device=") && set.contains("; Secure") && set.contains("; HttpOnly")
                    && set.contains("; Max-Age=7776000"), set);
            for (int i = 0; i < 40; i++) assertEquals(401, attempt(h, new InetSocketAddress("198.51.100." + i, 1), "ann", "no").status());
            var home = new InetSocketAddress("192.0.2.77", 1);
            assertEquals(429, attempt(h, home, "ann", "secret").status());
            var known = InProcess.post("/login").from(home).header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Cookie", set.split(";")[0]).body("login=ann&password=secret").send(h);
            assertEquals(204, known.status());
        }
    }

    @Test void withoutBcryptHashesAFailureIsQuick() throws Exception {
        Compile c = compile("FormLogin.class", API);
        try (Container app = c.app("t.MainWiring").property("security.login.bcrypt", "false").start()) {
            Handler h = app.get(Handler.class);
            login(h, "eve", "no");
            long started = System.nanoTime();
            for (int i = 0; i < 3; i++) assertEquals(401, login(h, "eve" + i, "no").status());
            long each = (System.nanoTime() - started) / 3_000_000;
            assertTrue(each < 150, each + " ms");
        }
    }

    @Test void aChangedRoleClosesTheSocket() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class}", API,
                "@Socket(\"/who\") public class Who implements SocketHandler {"
                        + " public void message(io.github.b077as.summer.http.WebSocket s, String text) throws Exception { s.send(Auth.id()); } }");
        for (boolean told : new boolean[]{true, false}) {
            try (Container app = c.app("t.MainWiring").property("server.port", "0")
                    .property("security.socket.recheck", told ? "1h" : "100ms").start()) {
                int port = app.get(WebServer.class).port().orElseThrow();
                var listener = new Listener();
                WebSocket socket = connect(port, "/who", cookieOverTheWire(port), listener);
                socket.sendText("?", true).join();
                assertEquals("ann", listener.next());
                c.change(app, "t.Accounts", "admin");
                if (told) app.get(Sessions.class).forget("ann");
                assertEquals("closed 1008", listener.next(), told ? "after forget" : "by the periodic check");
            }
        }
    }

    @Test void stayingLoggedInOutlastsIdlingButNotLoggingOut() throws Exception {
        Compile c = compile("{FormLogin.class, Database.class}", API, DATABASE);
        Compile memory = compile("FormLogin.class", API);
        for (Compile app_ : List.of(memory, c)) {
            var builder = app_.app("t.MainWiring").property("security.session.idle", "200ms")
                    .property("security.session.remember", "2s");
            if (app_ == c) builder.property("db.url", TestDb.fresh()).property("security.store", "database");
            try (Container app = builder.start()) {
                Handler h = app.get(Handler.class);
                var short_ = login(h, "ann", "secret");
                var stayed = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded")
                        .body("login=ann&password=secret&remember=on").send(h);
                assertTrue(!short_.header("Set-Cookie").contains("Max-Age"), short_.header("Set-Cookie"));
                assertTrue(stayed.header("Set-Cookie").contains("; Max-Age=2;"), stayed.header("Set-Cookie"));
                Thread.sleep(500);
                assertEquals(401, me(h, cookie(short_)).status());
                assertEquals(200, me(h, cookie(stayed)).status());
                app.get(Sessions.class).logoutAll("ann");
                assertEquals(401, me(h, cookie(stayed)).status());
                String again = cookie(InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded")
                        .body("login=ann&password=secret&remember=on").send(h));
                Thread.sleep(2200);
                assertEquals(401, me(h, again).status(), "remembering ends too");
            }
        }
    }

    @Test void aNewLoginPushesOutTheOldestPastTheLimit() throws Exception {
        Compile c = compile("{FormLogin.class, Database.class}", API, DATABASE);
        Compile memory = compile("FormLogin.class", API);
        for (Compile app_ : List.of(memory, c)) {
            var builder = app_.app("t.MainWiring").property("security.session.max-per-user", "2");
            if (app_ == c) builder.property("db.url", TestDb.fresh()).property("security.store", "database");
            try (Container app = builder.start()) {
                Handler h = app.get(Handler.class);
                String first = cookie(login(h, "ann", "secret"));
                Thread.sleep(20);
                String second = cookie(login(h, "ann", "secret"));
                Thread.sleep(20);
                String third = cookie(login(h, "ann", "secret"));
                assertEquals(401, me(h, first).status());
                assertEquals(200, me(h, second).status());
                assertEquals(200, me(h, third).status());
            }
        }
    }

    /** A user is shown where they are logged in, not where they once were. */
    @Test void aSessionThatRanOutIsNotListed() throws Exception {
        Compile c = compile("FormLogin.class", "@Controller public class Own { private final Sessions sessions; public Own(Sessions s) { sessions = s; }"
                + " @Get(\"/list\") String list() { return sessions.list().stream().map(s -> s.remembered() + \" \" + s.current()).toList().toString(); } }");
        try (Container app = c.app("t.MainWiring").property("security.session.idle", "400ms").start()) {
            Handler h = app.get(Handler.class);
            login(h, "ann", "secret");
            InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").body("login=ann&password=secret&remember=on").send(h);
            Thread.sleep(700);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals("[false true, true false]", InProcess.get("/list").header("Cookie", cookie).send(h).text());
        }
    }

    /** The user store ends the session while it is asked: a logout in another window. */
    @Test void aSessionThatEndsMeanwhileIsALoginRequired() throws Exception {
        Compile c = compile("FormLogin.class", "@Controller public class Own { private final Sessions sessions; public Own(Sessions s) { sessions = s; }"
                + " @Get(\"/list\") @Public String list() { return sessions.list().toString(); } }",
                "@Component public class Store extends MemorySessionStore { private int asked; public Store() { super(50); }"
                        + " @Override public Session get(String key) { return asked++ == 1 ? null : super.get(key); } }");
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String cookie = cookie(login(h, "ann", "secret"));
            assertEquals(401, InProcess.get("/list").header("Cookie", cookie).send(h).status());
        }
    }

    private static final String KEYS = "@Component public class Keys implements ApiKeyStore { public Optional<Account> byKeyHash(String hash) { return Optional.empty(); } }";

    /** An open route does not ask who is calling, so a credential it would not take is no reason to refuse. */
    @Test void anOpenStreamIsOpenWhateverTheCredential() throws Exception {
        Compile c = compile("{ApiKeys.class, ServerModule.class}", KEYS,
                "@Controller public class Files { @Get(\"/stream\") @Public void stream(Response r) { r.stream(out -> out.write(new byte[]{'o', 'k'})); }"
                        + " @Get(\"/plain\") @Public String plain() { return \"ok\"; } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            for (String path : List.of("/plain", "/stream")) {
                for (String host : List.of("localhost", "www.example.com")) {    // the second is plain HTTP from elsewhere
                    try (var socket = new java.net.Socket("127.0.0.1", port)) {
                        socket.setSoTimeout(5_000);
                        socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nX-API-Key: wrong\r\nConnection: close\r\n\r\n").getBytes());
                        String answer = new String(socket.getInputStream().readAllBytes());
                        assertTrue(answer.startsWith("HTTP/1.1 200"), path + " " + host + " " + answer);
                    }
                }
            }
        }
    }

    /** Collects what a socket receives; a close arrives as {@code closed <code>}. */
    private static final class Listener implements WebSocket.Listener {
        final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final StringBuilder part = new StringBuilder();

        @Override public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                received.add(part.toString());
                part.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            received.add("closed " + code);
            return null;
        }

        String next() throws InterruptedException { return String.valueOf(received.poll(5, TimeUnit.SECONDS)); }
    }

    private static WebSocket connect(int port, String path, String cookie, Listener listener) {
        return HttpClient.newHttpClient().newWebSocketBuilder().header("Cookie", cookie)
                .buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener).join();
    }

    private static String cookieOverTheWire(int port) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("login=ann&password=secret")).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    @Test void aSocketKnowsItsUserAndClosesWhenTheyLeave() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class}", API,
                "@Socket(\"/who\") public class Who implements SocketHandler {"
                        + " public void message(io.github.b077as.summer.http.WebSocket s, String text) throws Exception { s.send(Auth.id()); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var first = new Listener();
            var second = new Listener();
            WebSocket one = connect(port, "/who", cookie, first);
            WebSocket other = connect(port, "/who", cookieOverTheWire(port), second);
            one.sendText("?", true).join();
            assertEquals("ann", first.next());
            // logging out one session closes its socket and leaves the other
            var out = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/logout")).header("Cookie", cookie)
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpClient.newHttpClient().send(out, HttpResponse.BodyHandlers.discarding());
            assertEquals("closed 1008", first.next());
            other.sendText("?", true).join();
            assertEquals("ann", second.next());
            app.get(Sessions.class).logoutAll("ann");
            assertEquals("closed 1008", second.next());
        }
    }

    /** An error in the application's own code (a class that is missing, a stack too deep) ends that look, not all later ones. */
    @Test void theCheckOfOpenSocketsSurvivesAnError() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class}", API,
                "@Component public class Breaks implements Authenticator, java.util.function.Consumer<String> { private volatile boolean now;"
                        + " public void accept(String what) { now = true; }"
                        + " public Optional<User> authenticate(Request r) { return r.headers().first(\"X-Bad\") == null ? Optional.empty() : Optional.of(User.of(\"bad\")); }"
                        + " public Optional<User> recheck(Request r) { if (now && r.headers().first(\"X-Bad\") != null) throw new NoClassDefFoundError(\"t/Missing\"); return authenticate(r); } }",
                "@Socket(\"/who\") public class Who implements SocketHandler { }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").property("security.socket.recheck", "100ms").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            var bad = new Listener();
            var ann = new Listener();
            HttpClient.newHttpClient().newWebSocketBuilder().header("X-Bad", "1").buildAsync(URI.create("ws://127.0.0.1:" + port + "/who"), bad).join();
            connect(port, "/who", cookieOverTheWire(port), ann);
            c.change(app, "t.Breaks", "now");
            assertEquals("closed 1008", bad.next(), "who it is cannot be told");
            Thread.sleep(300);
            c.change(app, "t.Accounts", "admin");
            assertEquals("closed 1008", ann.next());
        }
    }

    /** Whoever counts connections in open and closed must not end below zero. */
    @Test void aSocketThatWasNeverOpenedToTheApplicationIsNotClosedToIt() throws Exception {
        Compile c = compile("{Security.class, ServerModule.class}",
                "@Component public class Gone implements Authenticator { public Optional<User> authenticate(Request r) { return Optional.of(User.of(\"ann\")); }"
                        + " public Optional<User> recheck(Request r) { return Optional.empty(); } }",
                "@Socket(\"/who\") public class Who implements SocketHandler, java.util.function.Supplier<String> { private final StringBuffer seen = new StringBuffer();"
                        + " public void open(io.github.b077as.summer.http.WebSocket s) { seen.append(\"open \"); }"
                        + " public void closed(io.github.b077as.summer.http.WebSocket s, int code, String reason) { seen.append(\"closed \"); }"
                        + " public String get() { return seen.toString(); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            var listener = new Listener();
            connect(app.get(WebServer.class).port().orElseThrow(), "/who", "a=b", listener);
            assertEquals("closed 1008", listener.next());
            Thread.sleep(300);
            assertEquals("", c.value(app, "t.Who"));
        }
    }

    @Test void stompDestinationsFollowTheSameRules() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class, Stomp.class}", API,
                "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                        + " r.group(\"/topic/admin/**\").role(\"admin\"); } }",
                "@Component public class Chat { private final Stomp stomp; public Chat(Stomp stomp) { this.stomp = stomp; }"
                        + " @Topic(\"/say\") void say(String text) { stomp.send(\"/topic/room\", Auth.id() + \": \" + text); }"
                        + " @Topic(\"/wipe\") @Allow(\"admin\") void wipe(String text) { stomp.send(\"/topic/room\", \"wiped\"); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var room = new Listener();
            WebSocket socket = stomp(port, cookie, room);
            frame(socket, "SUBSCRIBE\nid:1\ndestination:/topic/room\n\n");
            frame(socket, "SEND\ndestination:/say\n\nhi");
            String message = room.next();
            assertTrue(message.startsWith("MESSAGE") && message.contains("ann: hi"), message);
            frame(socket, "SEND\ndestination:/wipe\n\nx");
            assertTrue(room.next().startsWith("ERROR"), "ann is no admin");

            var spy = new Listener();
            frame(stomp(port, cookie, spy), "SUBSCRIBE\nid:1\ndestination:/topic/admin/audit\n\n");
            assertTrue(spy.next().startsWith("ERROR"), "nor may ann listen in");
        }
    }

    @Test void aTopicAndASocketCanBeLimited() throws Exception {
        Compile c = compile("{FormLogin.class, ServerModule.class, Stomp.class}", API,
                "@Socket(\"/who\") @Limit(value = 1, per = \"1h\") public class Who implements SocketHandler { }",
                "@Component public class Chat { private final Stomp stomp; public Chat(Stomp stomp) { this.stomp = stomp; }"
                        + " @Topic(\"/say\") @Limit(value = 2, per = \"1h\") void say(String text) { stomp.send(\"/topic/room\", text); } }");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            String cookie = cookieOverTheWire(port);
            var room = new Listener();
            WebSocket socket = stomp(port, cookie, room);
            frame(socket, "SUBSCRIBE\nid:1\ndestination:/topic/room\n\n");
            for (int i = 0; i < 2; i++) {
                frame(socket, "SEND\ndestination:/say\n\nhi" + i);
                assertTrue(room.next().contains("hi" + i));
            }
            frame(socket, "SEND\ndestination:/say\n\nonce too often");
            String refused = room.next();
            assertTrue(refused.startsWith("ERROR"), refused);

            connect(port, "/who", cookie, new Listener());
            var again = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class,
                    () -> connect(port, "/who", cookie, new Listener()));
            var handshake = (java.net.http.WebSocketHandshakeException) again.getCause();
            assertEquals(429, handshake.getResponse().statusCode());
        }
    }

    private static WebSocket stomp(int port, String cookie, Listener listener) throws Exception {
        WebSocket socket = connect(port, "/stomp", cookie, listener);
        frame(socket, "CONNECT\naccept-version:1.2\nhost:x\n\n");
        assertTrue(listener.next().startsWith("CONNECTED"));
        return socket;
    }

    private static void frame(WebSocket socket, String text) { socket.sendText(text + "\0", true).join(); }
}
