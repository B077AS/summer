package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.starter.WebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @MaxBody}, {@code Upload} and {@code InputStream}, from the annotation to the disk, over real connections. */
class UploadTest {
    @TempDir Path dir;
    private static final int MB = 1 << 20;

    private Compile compile(String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of("@Use(io.github.b077as.summer.starter.ServerModule.class) @App public class Main { }"));
        for (String s : sources) all.add("import io.github.b077as.summer.web.*; import java.io.*; import java.nio.file.*; " + s);
        return new Compile(dir.resolve("app" + System.nanoTime())).sources("t", all.toArray(String[]::new));
    }

    private static final String FILES = "@Controller public class Files2 {"
            + " private final Path target; public Files2(@Config(\"target\") Path target) { this.target = target; }"
            + " @Post(\"/videos\") @MaxBody(\"30MB\") String add(Upload video, Form form) throws IOException {"
            + "   if (form.field(\"fail\").isPresent()) throw new Conflict(\"no\");"
            + "   video.saveTo(target.resolve(\"video\")); return video.filename() + \" \" + video.size() + \" \" + form.field(\"title\").orElse(\"-\"); }"
            + " @Put(\"/raw/{name}\") @MaxBody(\"30MB\") long raw(String name, InputStream body) throws IOException { return Files.copy(body, target.resolve(name)); }"
            + " @Post(\"/json\") @MaxBody(\"3MB\") int json(Names names) { return names.names().size(); }"
            + " @Post(\"/little\") @MaxBody(\"1KB\") int little(Names names) { return names.names().size(); }"
            + " @Post(\"/usual\") int usual(Names names) { return names.names().size(); } }";

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        new Random(n).nextBytes(b);
        return b;
    }

    private static byte[] form(String field, String value, byte[] file) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(("--XX\r\nContent-Disposition: form-data; name=\"" + field + "\"\r\n\r\n" + value + "\r\n--XX\r\nContent-Disposition: form-data; "
                + "name=\"video\"; filename=\"a.mp4\"\r\nContent-Type: video/mp4\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.writeBytes(file);
        out.writeBytes("\r\n--XX--\r\n".getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private static HttpResponse<String> send(HttpClient client, int port, String method, String path, String type, byte[] body, String... more) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        if (type != null) request.header("Content-Type", type);
        for (int i = 0; i < more.length; i += 2) request.header(more[i], more[i + 1]);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static long count(Path folder) throws Exception {
        try (var files = Files.list(folder)) {
            return files.count();
        }
    }

    @Test void fromTheRequestToTheDisk() throws Exception {
        Path target = Files.createDirectories(dir.resolve("target"));
        Path spool = Files.createDirectories(dir.resolve("spool"));
        String type = "multipart/form-data; boundary=XX";
        try (Container app = compile("public record Names(List<String> names) { }", FILES).expectSuccess().app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1")
                .property("target", target.toString()).property("web.upload.dir", spool.toString()).start()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            for (HttpClient.Version version : HttpClient.Version.values()) {
                if (!version.name().equals("HTTP_1_1") && !version.name().equals("HTTP_2")) continue;
                try (HttpClient client = HttpClient.newBuilder().version(version).build()) {
                    byte[] video = bytes(20 * MB);
                    HttpResponse<String> added = send(client, port, "POST", "/videos", type, form("title", "h\u00e9", video));
                    assertEquals("a.mp4 " + video.length + " h\u00e9", added.body());
                    assertArrayEquals(video, Files.readAllBytes(target.resolve("video")));
                    assertEquals(500, send(client, port, "POST", "/videos", type, form("title", "x", video)).statusCode(), "there is one already");
                    Files.delete(target.resolve("video"));
                    assertEquals("a.mp4 3 x", send(client, port, "POST", "/videos", type, form("title", "x", bytes(3))).body(), "a small one takes the same route");
                    Files.delete(target.resolve("video"));
                    assertEquals(409, send(client, port, "POST", "/videos", type, form("fail", "x", video)).statusCode());
                    byte[] cut = Arrays.copyOf(form("title", "x", video), 5 * MB);
                    assertEquals(400, send(client, port, "POST", "/videos", type, cut).statusCode(), "no end");
                    assertEquals(413, send(client, port, "POST", "/videos", type, form("title", "x", bytes(31 * MB))).statusCode());

                    // a route for large files is none for large text: "a&a&a" takes thirty times its size once it is read
                    byte[] text = ("title=" + "x".repeat(MB)).getBytes(StandardCharsets.UTF_8);
                    assertEquals(413, send(client, port, "POST", "/videos", "application/x-www-form-urlencoded", text).statusCode());
                    byte[] many = "a&".repeat(10_001).getBytes(StandardCharsets.UTF_8);
                    assertEquals(400, send(client, port, "POST", "/videos", "application/x-www-form-urlencoded", many).statusCode());

                    assertEquals("" + video.length, send(client, port, "PUT", "/raw/" + version, "video/mp4", video).body());
                    assertArrayEquals(video, Files.readAllBytes(target.resolve(version.name())));
                    assertEquals(403, send(client, port, "PUT", "/raw/x", null, video, "Origin", "https://evil.test").statusCode());

                    String names = "{\"names\":[" + "\"abcdefgh\",".repeat(200_000) + "\"\"]}";
                    byte[] json = names.getBytes(StandardCharsets.UTF_8);
                    assertEquals("200001", send(client, port, "POST", "/json", "application/json", json).body(), "in memory, because it has to be");
                    assertEquals(413, send(client, port, "POST", "/usual", "application/json", json).statusCode());
                    assertEquals(413, send(client, port, "POST", "/little", "application/json", ("{\"names\":[\"" + "x".repeat(1100) + "\"]}").getBytes(StandardCharsets.UTF_8)).statusCode());
                    assertEquals("1", send(client, port, "POST", "/little", "application/json", "{\"names\":[\"x\"]}".getBytes(StandardCharsets.UTF_8)).body());
                }
                assertEquals(0, count(spool), "nothing stays behind");
            }
            assertEquals(2, count(target));
            assertEquals(413, InProcess.post("/little").header("Content-Type", "application/json").body("{\"names\":[\"" + "x".repeat(1100) + "\"]}")
                    .send(app.get(Handler.class)).status(), "in tests without a server too");
        }
    }

    /** The limit is that of the site the request is for, whichever way the site is found. */
    @Test void aSiteHasItsOwnRoutes() throws Exception {
        String route = "@Post(\"/in\") %s long add(InputStream body) throws IOException { return body.readAllBytes().length; } }";
        Compile c = new Compile(dir.resolve("sites")).sources("t", "import io.github.b077as.summer.web.*; @Use(io.github.b077as.summer.starter.ServerModule.class) @Site(\"blog\") @App public class Main { }",
                "import io.github.b077as.summer.web.*; import java.io.*; @Controller public class A { " + route.formatted(""),
                "import io.github.b077as.summer.web.*; import java.io.*; @Controller(site = \"blog\") public class B { " + route.formatted("@MaxBody(\"3MB\")"));
        try (Container app = c.expectSuccess().app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1")
                .property("server.sites.blog.domain", "localhost").start(); HttpClient client = HttpClient.newHttpClient()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            byte[] body = bytes(2 * MB);
            assertEquals(413, send(client, port, "POST", "/in", "a/b", body).statusCode());
            HttpRequest blog = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/in")).POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            assertEquals("" + body.length, client.send(blog, HttpResponse.BodyHandlers.ofString()).body());
        }
    }

    /** What the body could have cost is never paid for somebody who may not send it. */
    @Test void strangersAreRefusedBeforeTheirBodyIsRead() throws Exception {
        Compile c = new Compile(dir.resolve("closed")).sources("t",
                "@Use({io.github.b077as.summer.starter.ServerModule.class, io.github.b077as.summer.security.Security.class}) @App public class Main { }",
                "import io.github.b077as.summer.web.*; import java.io.*; @Controller public class Files2 {"
                        + " @Post(\"/videos\") @MaxBody(\"2GB\") String add(InputStream body) throws IOException { return \"\" + body.readAllBytes().length; } }");
        try (Container app = c.expectSuccess().app("t.MainWiring").property("server.port", "0").property("server.host", "127.0.0.1").start()) {
            try (Socket socket = new Socket("127.0.0.1", app.get(WebServer.class).port().orElseThrow())) {
                socket.setSoTimeout(5000);
                socket.getOutputStream().write("POST /videos HTTP/1.1\r\nHost: t\r\nContent-Length: 2000000000\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(answer.startsWith("HTTP/1.1 401"), answer);
                assertTrue(answer.toLowerCase().contains("connection: close"), answer);
            }
        }
    }

    @Test void aBodyThatGrowsTooLargeIsA413AlsoWrapped() throws Exception {
        Compile c = new Compile(dir.resolve("wrapped")).sources("t", "@io.github.b077as.summer.core.App @io.github.b077as.summer.core.Use("
                        + "io.github.b077as.summer.starter.ServerModule.class) public class Main { }",
                "import io.github.b077as.summer.web.*; import java.io.*; @Controller public class Api {"
                        + " @Post(\"/a\") @MaxBody(\"3MB\") long a(InputStream body) {"
                        + " try { return body.readAllBytes().length; } catch (IOException e) { throw new IllegalStateException(e); } } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("server.port", "0").start(); HttpClient client = HttpClient.newHttpClient()) {
            int port = app.get(WebServer.class).port().orElseThrow();
            byte[] large = new byte[4 << 20];
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/a"))
                    .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(large))).build();
            assertEquals(413, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), "the client's doing, not a 500");
        }
    }

    @Test void whatCannotWorkDoesNotCompile() throws Exception {
        String[][] wrong = {
                {"@Post(\"/a\") @MaxBody(\"lots\") void a(InputStream in) { }", "a size such as 500KB, 20MB or 2GB"},
                {"@Post(\"/a\") @MaxBody(\"0\") void a(InputStream in) { }", "a size such as"},
                {"@Post(\"/a\") @MaxBody(\"99999999999TB\") void a(InputStream in) { }", "a size such as"},
                {"@Get(\"/a\") @MaxBody(\"1MB\") void a() { }", "GET has no body"},
                {"@Post(\"/a\") @MaxBody(\"1MB\") void a(String q) { }", "no parameter reads the body"},
                {"@Post(\"/a\") void a() { } @MaxBody(\"1MB\") void b(InputStream in) { }", "here it would limit nothing"},
                {"@Get(\"/a\") void a(InputStream in) { }", "GET has no body to read"},
                {"@Post(\"/a\") void a(InputStream in, Upload file) { }", "a form cannot be read beside it"},
                {"@Post(\"/a\") void a(InputStream in, List<String> names) { }", null},
                {"@Post(\"/a\") void a(InputStream in, Map<String, String> json) { }", "only one parameter can be the body"}};
        for (String[] w : wrong) {
            Compile c = compile("@Controller public class A { " + w[0] + " }");
            if (w[1] == null) {
                c.expectSuccess();
                continue;
            }
            assertFalse(c.ok, w[0]);
            assertTrue(c.errors().contains(w[1]), w[0] + "\n" + c.errors());
        }
    }
}
