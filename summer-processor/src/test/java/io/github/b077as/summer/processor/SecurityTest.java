package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.security.SecurityGuard;
import io.github.b077as.summer.test.TestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** summer-security: what a stranger, a user and an admin can reach, odd paths included, and what fails the build. */
class SecurityTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.http.*; ";

    private Compile compile(String app, String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of(IMPORTS + app));
        for (String s : sources) all.add(IMPORTS + s);
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
    }

    private static final String APP = "@App @Use(Security.class) public class Main { }";

    /** The header names the user; a trailing {@code !} makes them an admin. */
    private static final String LOGIN = "@Component public class Header implements Authenticator {"
            + " public Optional<User> authenticate(Request r) {"
            + "   String who = r.headers().first(\"X-User\");"
            + "   if (who == null) return Optional.empty();"
            + "   return Optional.of(who.endsWith(\"!\") ? User.of(who, \"admin\") : User.of(who)); } }";

    private static final String API = "@Controller public class Api {"
            + " @Get(\"/me\") String me() { return Auth.id(); }"
            + " @Get(\"/health\") @Public String health() { return \"up\"; }"
            + " @Get(\"/admin/stats\") @Allow(\"admin\") String stats() { return \"stats\"; }"
            + " @Get(\"/reports\") @Can(\"report:read\") String reports() { return \"r\"; }"
            + " @Get(\"/things/{name}\") String thing(String name) { return name; }"
            + " @Post(\"/things\") @Allow({\"admin\", \"editor\"}) void add() { } }";

    private static final String BOSS = "@Controller(\"/boss\") @Allow(\"admin\") public class Boss {"
            + " @Get String all() { return \"all\"; }"
            + " @Get(\"/motto\") @Public String motto() { return \"motto\"; }"
            + " @Get(\"/door\") @Allow String door() { return \"door\"; } }";

    private static int status(Handler h, Method method, String path, String user) {
        InProcess.Call call = InProcess.request(method, path);
        if (user != null) call.header("X-User", user);
        return call.send(h).status();
    }

    private static int get(Handler h, String path, String user) { return status(h, Method.GET, path, user); }

    @Test void aRouteThatSaysNothingNeedsALogin() throws Exception {
        Compile c = compile(APP, LOGIN, API, BOSS).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, get(h, "/me", null));
            assertEquals("ann", InProcess.get("/me").header("X-User", "ann").send(h).text());
            assertEquals(401, status(h, Method.HEAD, "/me", null));
            assertEquals(200, get(h, "/health", null));
            assertEquals(401, get(h, "/admin/stats", null));
            assertEquals(403, get(h, "/admin/stats", "ann"));
            assertEquals(200, get(h, "/admin/stats", "root!"));
            assertEquals(403, get(h, "/reports", "root!"));
            assertEquals(403, status(h, Method.POST, "/things", "ann"));
            assertEquals(204, status(h, Method.POST, "/things", "root!"));
            // a method's annotation replaces the class's
            assertEquals(403, get(h, "/boss", "ann"));
            assertEquals(200, get(h, "/boss/motto", null));
            assertEquals(200, get(h, "/boss/door", "ann"));
            // a path nothing serves stays a 404
            assertEquals(404, get(h, "/nothing", null));
            // and nothing is left over from the last request
            assertEquals(401, get(h, "/me", null));
        }
    }

    @Test void oddSpellingsOfAPathGiveAwayNothing() throws Exception {
        Compile c = compile(APP, LOGIN, API, BOSS,
                "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                        + " r.group(\"/admin/**\").role(\"admin\"); r.open(\"/health\", \"/things/*\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            for (String path : List.of("/%61dmin/stats", "/admin/%73tats", "/admin/stats?x=/health")) {
                assertEquals(401, get(h, path, null), path);
                assertEquals(403, get(h, path, "ann"), path);
            }
            for (String path : List.of("//admin/stats", "/admin//stats", "/admin/stats/", "/admin%2Fstats", "/ADMIN/stats",
                    "/admin/stats;x=1", "/health/../admin/stats", "/things/%2e%2e/stats")) {
                int status = get(h, path, null);
                assertTrue(status == 400 || status == 404 || status == 401, path + " " + status);
            }
            assertEquals(200, get(h, "/things/x", null));
            for (String path : List.of("/things/a%2Fb", "/things/a%5Cb", "/things/a%00", "/things/a%0D%0A", "/things/a%2541",
                    "/things/a%E2%80%A8")) {
                assertEquals(400, get(h, path, null), path);
            }
            assertEquals(401, status(h, Method.POST, "/things", null));
        }
    }

    @Test void staticFilesAreClosedTooWhateverTheSpelling() throws Exception {
        Path web = Files.createDirectories(dir.resolve("web"));
        Files.createDirectories(web.resolve("admin"));
        Files.createDirectories(web.resolve("css"));
        Files.writeString(web.resolve("admin/secret.txt"), "secret");
        Files.writeString(web.resolve("css/site.css"), "body{}");
        Files.writeString(web.resolve("index.html"), "home");
        Compile c = compile(APP, LOGIN, API, "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                + " r.open(\"/\", \"/css/**\"); r.group(\"/admin/**\").role(\"admin\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("web.static.dir", web.toString()).start()) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/", null));
            assertEquals(200, get(h, "/css/site.css", null));
            assertEquals(401, get(h, "/index.html", null));
            assertEquals(401, get(h, "/admin/secret.txt", null));
            assertEquals(401, get(h, "/admin/missing.txt", null));
            assertEquals(403, get(h, "/admin/secret.txt", "ann"));
            assertEquals(200, get(h, "/admin/secret.txt", "root!"));
            // where the file system ignores case these name the same file, and its own rules still apply
            for (String path : List.of("/ADMIN/secret.txt", "/Admin/SECRET.TXT", "/admin%5Csecret.txt", "/css/..%2Fadmin/secret.txt")) {
                var result = InProcess.get(path).header("X-User", "ann").send(h);
                assertTrue(result.status() >= 400 && !result.text().contains("secret\n") && !result.text().equals("secret"),
                        path + " " + result.status());
            }
        }
    }

    @Test void aRuleAboutAnIndexFileCountsForItsDirectoryToo() throws Exception {
        Path web = Files.createDirectories(dir.resolve("web"));
        for (String d : List.of("admin", "open", "first")) {
            Files.writeString(Files.createDirectories(web.resolve(d)).resolve("index.html"), d);
        }
        Compile c = compile(APP, LOGIN, API, "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                + " r.open(\"/first/\"); r.group(\"/admin/index.html\").role(\"admin\"); r.group(\"/first/index.html\").role(\"admin\"); r.open(\"/**\"); } }")
                .expectSuccess();
        try (Container app = c.app("t.MainWiring").property("web.static.dir", web.toString()).start()) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/open/", null));
            for (String path : List.of("/admin/index.html", "/admin/")) {
                assertEquals(401, get(h, path, null), path);
                assertEquals(403, get(h, path, "ann"), path);
                assertEquals(200, get(h, path, "root!"), path);
            }
            assertEquals(200, get(h, "/first/", null), "the first rule that fits counts, and that opens the directory");
            assertEquals(401, get(h, "/first/index.html", null));
        }
    }

    @Test void publicByDefaultWhenAskedAndAnnotationsStillClose() throws Exception {
        Compile c = compile(APP, LOGIN, API).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("security.default", "public").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/things/x", null));
            assertEquals(401, get(h, "/admin/stats", null));
            assertEquals(401, get(h, "/me", null));   // Auth.id() for a stranger
        }
    }

    @Test void theGuardListsWhatStrangersReach() throws Exception {
        Compile c = compile(APP, LOGIN, API, "@Component public class Paths implements SecurityRules { public void rules(Rules r) {"
                + " r.open(\"/things/free\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            // /things/{name} is open for one value of name, so it is listed
            assertEquals(List.of("GET /health", "GET /things/{name}"), app.get(SecurityGuard.class).publicRoutes());
        }
    }

    @Test void theOpeningRequestOfASocketIsChecked() throws Exception {
        Compile c = compile(APP, LOGIN, API,
                "@Socket(\"/ws\") @Allow(\"admin\") public class Ws implements SocketHandler { }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, get(h, "/ws", null));
            assertEquals(403, get(h, "/ws", "ann"));
        }
    }

    @Test void filtersSeeTheCaller() throws Exception {
        Compile c = compile(APP, LOGIN, API, "@Component public class Who implements Filter {"
                + " public void filter(Exchange e, Next next) throws Exception {"
                + "   e.response().header(\"X-Seen\", String.valueOf(Auth.userOrNull() != null)); next.proceed(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            var result = InProcess.get("/me").header("X-User", "ann").send(app.get(Handler.class));
            assertEquals("true", result.header("X-Seen"));
        }
    }

    @Test void theTestClientCanBeAUser() throws Exception {
        Compile c = compile(APP, API).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            TestClient client = TestClient.to(app);
            client.get("/me").send().expect(401);
            assertEquals("ann", client.asUser("ann").get("/me").send().expect(200).text());
            client.asUser("ann").get("/admin/stats").send().expect(403);
            client.asUser("root", "admin").get("/admin/stats").send().expect(200);
            client.get("/me").send().expect(401);
        }
    }

    @Test void theUserIsLookedUpOnlyWhenNeededAndOnlyOnce() throws Exception {
        Compile c = compile(APP, "@Component public class Counting implements Authenticator, java.util.function.Supplier<Integer> {"
                        + " private int lookups;"
                        + " public Optional<User> authenticate(Request r) { lookups++; return Optional.of(User.of(\"ann\")); }"
                        + " public Integer get() { return lookups; } }",
                "@Controller public class Api {"
                        + " @Get(\"/open\") @Public String open() { return \"\"; }"
                        + " @Get(\"/thrice\") String thrice() {"
                        + "   return Auth.user() == Auth.user() && Auth.id().equals(\"ann\") ? \"same\" : \"different\"; } }")
                .expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(200, get(h, "/open", null));
            assertEquals(404, get(h, "/nothing", null));
            assertEquals(0, c.value(app, "t.Counting"));
            assertEquals("same", InProcess.get("/thrice").send(h).text());
            assertEquals(1, c.value(app, "t.Counting"));
        }
    }

    private void fails(String expected, String app, String... sources) throws Exception {
        Compile c = compile(app, sources);
        assertFalse(c.ok, "should not compile");
        assertTrue(c.errors().contains(expected), c.errors());
    }

    @Test void annotationsThatWouldProtectNothingFailTheBuild() throws Exception {
        fails("add @Use(Security.class)", "@App public class Main { }", API);
        fails("cannot be combined", APP, "@Controller public class Api { @Get @Public @Allow String a() { return \"\"; } }");
        fails("would protect nothing", APP, API, "@Component public class Service { @Allow(\"admin\") public void wipe() { } }");
        fails("would protect nothing", APP, API, "@Controller(\"/x\") public class More { @Allow void helper() { }"
                + " @Get String a() { return \"\"; } }");
        fails("would protect nothing", APP, API, "@Allow public abstract class Base { }");
        fails("a blank one", APP, "@Controller public class Api { @Get @Allow(\"\") String a() { return \"\"; } }");
        fails("nothing would be protected", APP);
        fails("every route would be open", "@App public class Main { }",
                "@Controller public class Api { @Get String a() { return String.valueOf(Auth.userOrNull()); } }");
    }
}
