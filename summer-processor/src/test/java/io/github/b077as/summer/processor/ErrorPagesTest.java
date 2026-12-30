package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A {@code @Catch} method that returns a page, and the static files of the application's jar behind a guard. */
class ErrorPagesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.pages.*; import io.github.b077as.summer.http.*; ";
    private static final String BROWSER = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

    private static final String VIEW = "@View(\"oops\") public record Oops(int status, String text) { }";
    private static final String API = "@Controller public class Api { @Get(\"/teapot\") String t() { throw new IllegalStateException(\"db password is 123\"); }"
            + " @Get(\"/busy\") String b() { throw new Busy(); } @Get(\"/items/{id}\") String i(int id) { return \"\" + id; } }";
    private static final String BUSY = "public class Busy extends HttpError { private static final long serialVersionUID = 1L;"
            + " public Busy() { super(Status.of(503), \"later\"); } @Override public Map<String, String> headers() { return Map.of(\"Retry-After\", \"7\"); } }";
    private static final String ERRORS = "@Component public class Errors { @Catch Oops http(HttpError e) { return new Oops(e.status().code(), e.getMessage()); }"
            + " @Catch Oops any(Exception e) { return new Oops(500, \"our fault\"); } }";

    private Compile compile(String app, String... types) throws IOException {
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        c.resource("templates/oops.html", "<h1>{status}</h1><p>{text}</p>");
        List<String> all = new ArrayList<>(List.of(IMPORTS + app));
        for (String type : types) all.add(IMPORTS + type);
        return c.sources("t", all.toArray(String[]::new));
    }

    private static final String APP = "@App @Use(Pages.class) public class Main { }";

    @Test void aBrowserGetsThePageWithTheStatusOfTheError() throws Exception {
        try (Container app = compile(APP, VIEW, API, BUSY, ERRORS).expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var missing = InProcess.get("/nowhere").header("Accept", BROWSER).send(h);
            assertEquals(404, missing.status());
            assertEquals("text/html; charset=utf-8", missing.header("Content-Type"));
            assertEquals("<h1>404</h1><p>no such resource</p>", missing.text().strip());
            assertEquals(400, InProcess.get("/items/x").header("Accept", BROWSER).send(h).status());
            var wrong = InProcess.post("/teapot").header("Accept", BROWSER).send(h);
            assertEquals(405, wrong.status());
            assertEquals("GET", wrong.header("Allow"));
            var busy = InProcess.get("/busy").header("Accept", BROWSER).send(h);
            assertEquals(503, busy.status());
            assertEquals("7", busy.header("Retry-After"));
            var failed = InProcess.get("/teapot").header("Accept", BROWSER).send(h);
            assertEquals(500, failed.status());
            assertEquals("<h1>500</h1><p>our fault</p>", failed.text().strip());
            assertEquals(404, InProcess.get("/nowhere").header("HX-Request", "true").header("Accept", "*/*").send(h).status());
            assertTrue(InProcess.get("/nowhere").header("HX-Request", "true").header("Accept", "*/*").send(h).text().contains("<h1>404"));
        }
    }

    @Test void whoDidNotAskForAPageIsAnsweredAsWithoutTheMethod() throws Exception {
        Compile plain = compile(APP, VIEW, API, BUSY).expectSuccess();
        Compile pages = compile(APP, VIEW, API, BUSY, ERRORS).expectSuccess();
        try (Container without = plain.app("t.MainWiring").start(); Container with = pages.app("t.MainWiring").start()) {
            for (String accept : new String[] {null, "*/*", "application/json", "application/json, text/html;q=0.5", "text/html;q=0", "image/png"}) {
                for (String path : List.of("/nowhere", "/busy", "/items/x")) {
                    var a = call(path, accept).send(without.get(Handler.class));
                    var b = call(path, accept).send(with.get(Handler.class));
                    assertEquals(a.status(), b.status(), path + " " + accept);
                    assertEquals(a.text(), b.text(), path + " " + accept);
                    assertEquals("application/problem+json", b.header("Content-Type"));
                    assertEquals(a.header("Retry-After"), b.header("Retry-After"));
                    assertTrue(b.header("Vary").contains("Accept"), "a cache must not hand this to a browser");
                }
                var failed = call("/teapot", accept).send(with.get(Handler.class));   // as an exception nobody catches
                assertEquals(500, failed.status());
                assertFalse(failed.text().contains("<h1>") || failed.text().contains("123"), failed.text());
            }
        }
    }

    private static InProcess.Call call(String path, String accept) {
        var call = InProcess.get(path);
        return accept == null ? call : call.header("Accept", accept);
    }

    @Test void theMethodMayChooseAnotherStatusOrFail() throws Exception {
        try (Container app = compile(APP, VIEW, API, BUSY, "@Component public class Errors {"
                + " @Catch Oops gone(NotFound e, Request request, Response response) { response.status(410); return new Oops(410, request.rawPath()); }"
                + " @Catch Oops busy(Busy e) { throw new Forbidden(\"no\"); }"
                + " @Catch Oops state(IllegalStateException e) { throw new IllegalArgumentException(\"also broken\"); } }").expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var gone = InProcess.get("/nowhere").header("Accept", BROWSER).send(h);
            assertEquals(410, gone.status());
            assertTrue(gone.text().contains("/nowhere"));
            assertEquals(403, InProcess.get("/busy").header("Accept", BROWSER).send(h).status());
            var broken = InProcess.get("/teapot").header("Accept", BROWSER).send(h);
            assertEquals(500, broken.status());
            assertFalse(broken.text().contains("broken"), broken.text());
        }
    }

    @Test void anApiClientIsPassedOnToTheNextMethod() throws Exception {
        Compile c = compile(APP, VIEW, API, BUSY, "public record ApiError(String text) { }", "@Component public class Errors {"
                + " @Catch Oops gone(NotFound e) { return new Oops(404, \"page\"); }"
                + " @Catch ApiError all(HttpError e, Response response) { response.status(e.status()); return new ApiError(e.getMessage()); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("<h1>404</h1><p>page</p>", InProcess.get("/nowhere").header("Accept", BROWSER).send(h).text().strip());
            var script = InProcess.get("/nowhere").header("Accept", "application/json").send(h);
            assertEquals(404, script.status());
            assertEquals("{\"text\":\"no such resource\"}", script.text());
            assertTrue(script.header("Vary").contains("Accept"), "a cache must not hand this to a browser");
        }
    }

    @Test void theApiDescriptionDoesNotMindThePage() throws Exception {
        Compile c = compile("@App @Use({Pages.class, io.github.b077as.summer.openapi.OpenApi.class}) public class Main { }", VIEW, ERRORS, "@Controller public class Api {"
                + " /** One.\n * @throws NotFound no such item */ @Get(\"/items/{id}\") String i(int id) { throw new NotFound(\"x\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            assertTrue(InProcess.get("/openapi.json").send(app.get(Handler.class)).text().contains("\"404\""));
        }
    }

    // ------------------------------------------------------------------ with security

    private static final String SECURED = "import io.github.b077as.summer.security.*; ";

    @Test void aStrangerIsStillSentToTheLoginPage() throws Exception {
        Compile c = compile(SECURED + "@App @Use({Pages.class, FormLogin.class}) public class Main { }", VIEW, ERRORS,
                SECURED + "public record Account(String id, String passwordHash, Set<String> roles) implements User { }",
                SECURED + "@Component public class Accounts implements UserStore { public Optional<Account> byId(String id) { return Optional.empty(); }"
                        + " public Optional<Account> byLogin(String login) { return Optional.empty(); } }",
                "@Controller public class Api { @Get(\"/me\") String me() { return \"me\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("security.login.page", "/login").start()) {
            var r = InProcess.get("/me").header("Accept", BROWSER).send(app.get(Handler.class));
            assertEquals(303, r.status());
            assertEquals("/login?next=%2Fme", r.header("Location"));
            assertEquals("", r.text());
            assertEquals(401, InProcess.get("/me").send(app.get(Handler.class)).status());
        }
    }

    /** A script would follow the 303 by itself and put the login page into the part of the page it asked for. */
    @Test void aScriptOfAStrangerSendsTheBrowserToTheLoginPage() throws Exception {
        for (String login : List.of("FormLogin", "OpenIdLogin")) {
            Compile c = compile(SECURED + "@App @Use({Pages.class, " + login + ".class}) public class Main { }",
                    SECURED + "public record Account(String id, String passwordHash, Set<String> roles) implements User { }",
                    SECURED + "@Component public class Accounts implements UserStore, OpenIdUsers { public Optional<Account> byId(String id) { return Optional.empty(); }"
                            + " public Optional<Account> byLogin(String login) { return Optional.empty(); }"
                            + " public Optional<Account> byIdentity(Map<String, Object> claims) { return Optional.empty(); } }",
                    "@Controller public class Api { @Get(\"/me\") String me() { return \"me\"; } @Post(\"/me\") String change() { return \"me\"; } }").expectSuccess();
            String page = login.equals("FormLogin") ? "/login" : "/login/openid";
            try (Container app = c.app("t.MainWiring").property("security.openid.issuer", "https://login.example.com")
                    .property("security.openid.client-id", "shop").property("security.openid.client-secret", "secret").start()) {
                Handler h = app.get(Handler.class);
                // what htmx and pages.js send: a window does not ask for text/html
                for (String[] script : new String[][] {{"HX-Request", "text/html"}, {"Summer-Modal", "*/*"}}) {
                    var r = InProcess.get("/me").header("Accept", script[1]).header(script[0], "true")
                            .header("HX-Current-URL", "http://localhost/board?page=2#notes").send(h);
                    assertEquals(204, r.status(), login + " " + script[0]);
                    assertEquals(page + "?next=%2Fboard%3Fpage%3D2", r.header("HX-Redirect"), "back to the page, not to the part of it");
                    for (String odd : List.of("http://localhost//evil.example/x", "http://localhost/\\evil.example", "javascript:alert(1)", "/board", "")) {
                        assertEquals(page + "?next=%2Fme", InProcess.get("/me").header("Accept", script[1]).header(script[0], "true")
                                .header("HX-Current-URL", odd).send(h).header("HX-Redirect"), odd);
                    }
                    assertEquals(page + "?next=%2Fphish", InProcess.get("/me").header("Accept", script[1]).header(script[0], "true")
                            .header("HX-Current-URL", "https://evil.example/phish").send(h).header("HX-Redirect"), "only ever a path of this site");
                    assertEquals(401, InProcess.post("/me").header("Accept", script[1]).header(script[0], "true").send(h).status());
                }
                assertEquals(page + "?next=%2Fme", InProcess.get("/me").header("Accept", "text/html").header("HX-Request", "true").header("HX-Boosted", "true")
                        .header("HX-Current-URL", "http://localhost/board").send(h).header("HX-Redirect"), "a link leads on to where it goes");
                assertEquals(page + "?next=%2Fme", InProcess.get("/me").header("Accept", BROWSER)
                        .header("HX-Current-URL", "http://localhost/board").send(h).header("Location"));
                assertEquals(303, InProcess.get("/me").header("Accept", BROWSER).send(h).status());
            }
        }
    }

    @Test void theStaticFolderIsServedUnlessItIsALibrarysOrSwitchedOff() throws Exception {
        String api = "@Controller public class Api { @Get(\"/x\") String x() { return \"\"; } }";
        Compile own = compile(APP, api).expectSuccess();
        own.resource("static/a.txt", "mine");
        assertEquals("mine", fetch(own, "/a.txt"));
        assertEquals("404", fetch(own, "/a.txt", "web.static.dir", ""));
        assertEquals("mine", fetch(own, "/a.txt", "web.static.dir", "classpath:static"));

        Path library = Files.createDirectories(dir.resolve("library/static")).getParent();
        Files.writeString(library.resolve("static/a.txt"), "theirs");
        Compile uses = new Compile(dir.resolve("uses")).library(new Compile(library)).sources("t", "@App public class Main { }", IMPORTS + api).expectSuccess();
        assertEquals("404", fetch(uses, "/a.txt"), "a library does not publish its files by itself");
        assertEquals("theirs", fetch(uses, "/a.txt", "web.static.dir", "classpath:static"));
    }

    private static String fetch(Compile c, String path, String... property) throws Exception {
        var builder = c.app("t.MainWiring");
        if (property.length > 0) builder.property(property[0], property[1]);
        try (Container app = builder.start()) {
            var r = InProcess.get(path).send(app.get(Handler.class));
            return r.status() == 200 ? r.text() : String.valueOf(r.status());
        }
    }

    /** From a jar and from the directory before it is packed: the rules are about the name of the file, however it is asked for. */
    @Test void theRulesAboutPathsHoldForFilesOfTheApplication() throws Exception {
        String[] files = {"static/index.html", "static/css/site.css", "static/admin/secret.txt", "static/admin/index.html"};
        for (boolean jar : new boolean[] {true, false}) {
            Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
            if (jar) {
                Path file = dir.resolve("files.jar");
                try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(file))) {
                    for (String folder : List.of("static/", "static/css/", "static/admin/")) out.putNextEntry(new ZipEntry(folder));
                    for (String name : files) {
                        out.putNextEntry(new ZipEntry(name));
                        out.write(name.getBytes());
                    }
                }
                c.library(new Compile(file));
            } else {
                for (String name : files) c.resource(name, name);
            }
            c.sources("t", SECURED + "@App @Use(Security.class) public class Main { }", SECURED + IMPORTS + "@Controller public class Api { @Get(\"/x\") String x() { return \"\"; } }",
                    SECURED + IMPORTS + "@Component public class Header implements Authenticator { public Optional<User> authenticate(Request r) {"
                            + " String who = r.headers().first(\"X-User\"); return who == null ? Optional.empty() : Optional.of(User.of(who)); } }",
                    SECURED + "@Component public class Paths implements SecurityRules { public void rules(Rules r) { r.open(\"/\", \"/css/**\", \"/admin/\");"
                            + " r.group(\"/admin/**\").role(\"admin\"); } }").expectSuccess();
            try (var loader = (URLClassLoader) c.type("t.Main").getClassLoader();   // Windows keeps a jar that is open
                 Container app = c.app("t.MainWiring").property("web.static.dir", "classpath:static").start()) {
                assertEquals(jar ? "jar" : "file", loader.getResource("static").getProtocol());
                Handler h = app.get(Handler.class);
                assertEquals("static/index.html", InProcess.get("/").send(h).text());
                assertEquals("static/css/site.css", InProcess.get("/css/site.css").send(h).text());
                assertEquals(401, InProcess.get("/admin/secret.txt").send(h).status());
                assertEquals(401, InProcess.get("/index.html").send(h).status());
                for (String path : List.of("/admin/secret.txt", "/ADMIN/secret.txt", "/Admin/SECRET.TXT", "/admin%5Csecret.txt", "/admin%2Fsecret.txt",
                        "/css/..%2Fadmin/secret.txt", "/admin/index.html", "/ADMIN/")) {
                    var r = InProcess.get(path).header("X-User", "ann").send(h);
                    assertTrue(r.status() >= 400, path + " " + r.status());
                    assertFalse(r.text().contains("static/admin"), path);
                }
            }
        }
    }

    @Test void eachSiteHasItsOwnPageAndItsOwnFiles() throws Exception {
        Compile c = new Compile(dir.resolve("sites"));
        c.resource("templates/oops.html", "<h1>{status}</h1><p>{text}</p>");
        c.resource("static/a.txt", "main");
        c.resource("static/blog/only.txt", "blog");
        c.resource("static/blog/a.txt", "blog");
        c.sources("t", IMPORTS + "@App @Use({io.github.b077as.summer.starter.ServerModule.class, Pages.class}) @Site(\"blog\") public class Main { }", IMPORTS + VIEW,
                IMPORTS + "@Controller public class Home { @Get(\"/\") String i() { return \"\"; } @Catch Oops e(HttpError e) { return new Oops(e.status().code(), \"home\"); } }",
                IMPORTS + "@Controller(site = \"blog\") public class Blog { @Get(\"/\") String i() { return \"\"; } @Catch Oops e(HttpError e) { return new Oops(e.status().code(), \"blog\"); } }")
                .expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.enabled", "false").property("server.sites.blog.port", "8081").start()) {
            Handler main = app.get(Handler.class);
            Handler blog = app.get(io.github.b077as.summer.starter.WebServer.class).handler("blog");
            assertEquals("main", InProcess.get("/a.txt").send(main).text());
            assertEquals("blog", InProcess.get("/a.txt").send(blog).text());
            assertEquals("blog", InProcess.get("/only.txt").send(blog).text());
            for (String path : List.of("/only.txt", "/blog/only.txt", "/BLOG/only.txt", "/blog%2Fonly.txt")) {
                assertTrue(InProcess.get(path).send(main).status() >= 400, path + " belongs to the other site");
            }
            assertTrue(InProcess.get("/x").header("Accept", BROWSER).send(main).text().contains("home"));
            var r = InProcess.get("/x").header("Accept", BROWSER).send(blog);
            assertTrue(r.text().contains("blog"));
            assertNull(r.header("Allow"));
        }
    }
}
