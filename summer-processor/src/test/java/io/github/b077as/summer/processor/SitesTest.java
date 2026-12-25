package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Site}: more websites in one application, each with its own routes. */
class SitesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.starter.*; ";
    private static final String APP = "@App @Use(ServerModule.class) @Site(\"blog\") public class Main { }";
    private static final String HOME = "@Controller public class Home { @Get(\"/\") public String index() { return \"portfolio\"; } "
            + "@Get(\"/only-main\") public String own() { return \"main\"; } }";
    private static final String BLOG = "@Controller(site = \"blog\") public class Blog { @Get(\"/\") public String index() { return \"blog\"; } "
            + "@Get(\"/only-blog\") public String own() { return \"blog\"; } }";

    private Compile compile(String... sources) throws Exception {
        String[] all = new String[sources.length];
        for (int i = 0; i < sources.length; i++) all[i] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all);
    }

    private static String get(int port, String path, String host, String... headers) throws IOException {
        StringBuilder more = new StringBuilder();
        for (String header : headers) more.append(header).append("\r\n");
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n" + more + "Connection: close\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void assertAnswers(String response, int status, String body) {
        assertTrue(response.startsWith("HTTP/1.1 " + status) && response.endsWith(body), response);
    }

    @Test void aSiteOnItsOwnPortServesItsOwnRoutesAndFiles() throws Exception {
        Compile c = compile(APP, HOME, BLOG).expectSuccess();
        Path mainFiles = Files.createDirectories(dir.resolve("main-files"));
        Path blogFiles = Files.createDirectories(dir.resolve("blog-files"));
        Files.writeString(mainFiles.resolve("a.txt"), "main file");
        Files.writeString(blogFiles.resolve("b.txt"), "blog file");
        try (Container app = c.app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1")
                .property("server.sites.blog.port", "8081").property("web.static.dir", mainFiles.toString())
                .property("web.sites.blog.static.dir", blogFiles.toString()).start()) {
            int main = app.get(WebServer.class).port().orElseThrow();
            int blog = app.get(WebServer.class).port("blog").orElseThrow();
            assertAnswers(get(main, "/", "x"), 200, "portfolio");
            assertAnswers(get(blog, "/", "x"), 200, "blog");
            assertTrue(get(main, "/only-blog", "x").startsWith("HTTP/1.1 404"));
            assertTrue(get(blog, "/only-main", "x").startsWith("HTTP/1.1 404"));
            assertAnswers(get(main, "/a.txt", "x"), 200, "main file");
            assertAnswers(get(blog, "/b.txt", "x"), 200, "blog file");
            assertTrue(get(blog, "/a.txt", "x").startsWith("HTTP/1.1 404"));
            assertTrue(get(main, "/b.txt", "x").startsWith("HTTP/1.1 404"));
        }
    }

    @Test void aSiteByHostNameSharesThePort() throws Exception {
        Compile c = compile(APP, HOME, BLOG).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1")
                .property("server.sites.blog.domain", "blog.example.com, blog.localhost").start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            assertAnswers(get(port, "/", "blog.example.com"), 200, "blog");
            assertAnswers(get(port, "/", "Blog.Example.COM.:" + port), 200, "blog");
            assertAnswers(get(port, "/", "blog.localhost:" + port), 200, "blog");
            assertAnswers(get(port, "/", "example.com"), 200, "portfolio");
            assertAnswers(get(port, "/", "blog.example.com.evil.test"), 200, "portfolio");
        }
    }

    @Test void mistakesStopTheBuildOrTheStart() throws Exception {
        refused("there is no site \"blog\"", "@App @Use(ServerModule.class) public class Main { }", HOME, BLOG);
        refused("add @Use(ServerModule.class)", "@App @Site(\"blog\") public class Main { }", HOME, BLOG);
        refused("has nothing to serve", APP, HOME);
        refused("is on the main site", APP, BLOG);
        refused("two routes for", APP, HOME, BLOG, "@Controller(site = \"blog\") public class Other { @Get(\"/\") public String i() { return \"\"; } }");

        Compile c = compile(APP, HOME, BLOG).expectSuccess();
        for (String[] wrong : new String[][] {{"server.enabled", "true"}, {"server.sites.blog.domain", "a.example,,b.example"}, {"server.sites.blog.domain", "a.example,A.example"}, {"server.sites.blgo.port", "1"}, {"web.sites.blgo.compression.enabled", "true"}}) {
            var builder = c.app("t.MainWiring").property("server.port", "0").property(wrong[0], wrong[1]);
            assertThrows(Exception.class, () -> builder.start().close(), wrong[0]);
        }
    }

    private static final String SECURED = "import io.github.b077as.summer.security.*; ";

    @Test void aLoginIsGoodOnOneSiteAndOpenRulesStayOnTheirs() throws Exception {
        Compile c = compile(SECURED + "@App @Use({ServerModule.class, FormLogin.class}) @Site(value = \"blog\", use = FormLogin.class) public class Main { }",
                SECURED + "public record Account(String id, String passwordHash, Set<String> roles) implements User { }",
                SECURED + "@Component public class Accounts implements UserStore { private final Account ann = new Account(\"ann\", Passwords.hash(\"secret\"), Set.of()); "
                        + "public Optional<Account> byId(String id) { return Optional.of(ann); } public Optional<Account> byLogin(String login) { return Optional.of(ann); } }",
                SECURED + "@Component public class Paths implements SecurityRules { public void rules(Rules r) { "
                        + "r.open(\"/shared\"); r.site(\"blog\").open(\"/feed\"); r.group(\"/admin/**\").role(\"admin\"); } }",
                "@Controller public class Home { @Get(\"/me\") public String me() { return \"main\"; } @Get(\"/shared\") public String s() { return \"s\"; } "
                        + "@Get(\"/feed\") public String f() { return \"f\"; } @Get(\"/admin/x\") public String a() { return \"a\"; } }",
                "@Controller(site = \"blog\") public class Blog { @Get(\"/me\") public String me() { return \"blog\"; } @Get(\"/shared\") public String s() { return \"s\"; } "
                        + "@Get(\"/feed\") public String f() { return \"f\"; } @Get(\"/admin/x\") public String a() { return \"a\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.enabled", "false").property("server.sites.blog.port", "8081").start()) {
            Handler main = app.get(Handler.class);
            Handler blog = app.get(WebServer.class).handler("blog");
            assertEquals(200, InProcess.get("/shared").send(main).status());
            assertEquals(401, InProcess.get("/shared").send(blog).status(), "opened on the main site only");
            assertEquals(401, InProcess.get("/feed").send(main).status(), "opened on the blog only");
            assertEquals(200, InProcess.get("/feed").send(blog).status());

            String here = login(main);
            String there = login(blog);
            assertTrue(here.startsWith("__Host-session="), here);
            assertTrue(there.startsWith("__Host-session-blog="), there);
            assertEquals(200, InProcess.get("/me").header("Cookie", here).send(main).status());
            assertEquals(200, InProcess.get("/me").header("Cookie", there).send(blog).status());
            assertEquals(401, InProcess.get("/me").header("Cookie", here).send(blog).status());
            assertEquals(401, InProcess.get("/me").header("Cookie", there).send(main).status());
            // the same token under the other name opens nothing either
            assertEquals(401, InProcess.get("/me").header("Cookie", here.replace("session=", "session-blog=")).send(blog).status());
            assertEquals(401, InProcess.get("/me").header("Cookie", there.replace("session-blog=", "session=blog ")).send(main).status());
            assertEquals(403, InProcess.get("/admin/x").header("Cookie", there).send(blog).status(), "a restriction counts on every site");
        }
    }

    @Test void rulesForASiteThatDoesNotExistStopTheStart() throws Exception {
        Compile c = compile(SECURED + "@App @Use({ServerModule.class, Security.class}) public class Main { }", HOME,
                SECURED + "@Component public class Paths implements SecurityRules { public void rules(Rules r) { r.site(\"blgo\").group(\"/admin/**\").role(\"admin\"); } }")
                .expectSuccess();
        var builder = c.app("t.MainWiring").property("server.enabled", "false");
        assertThrows(Exception.class, () -> builder.start().close());
    }

    private static String login(Handler site) {
        var result = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=ann&password=secret").send(site);
        assertEquals(204, result.status(), result.text());
        return result.header("Set-Cookie").split(";")[0];
    }

    private void refused(String why, String... sources) throws Exception {
        Compile c = compile(sources);
        assertTrue(!c.ok && c.errors().contains(why), c.errors());
    }
}
