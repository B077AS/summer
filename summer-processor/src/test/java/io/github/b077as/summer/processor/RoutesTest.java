package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Controllers: what each parameter is bound from, what clients see when they get it wrong, and what fails the build. */
class RoutesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.http.Response; ";

    private Compile compile(String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of("@App public class Main { }"));
        for (String s : sources) all.add(IMPORTS + s);
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
    }

    private static final String[] API = {
            "public record Item(String name, int count) { }",
            "public enum Color { RED, DARK_BLUE }",
            "@Controller(\"/api\") public class Api {"
                    + " @Get(\"/echo/{id}\") String echo(long id, Optional<String> q, List<Integer> n, Color color, @Header(\"X-Who\") Optional<String> who) {"
                    + "   return id + \" \" + q.orElse(\"-\") + \" \" + n + \" \" + color + \" \" + who.orElse(\"-\"); }"
                    + " @Get(\"/echo/fixed\") String fixed() { return \"fixed\"; }"
                    + " @Get(\"/name/{name}\") String name(String name) { return name; }"
                    + " @Post(\"/items\") List<Item> add(List<Item> items) { return items; }"
                    + " @Put(\"/items\") Item put(Item item, Response response) { response.status(201); return item; }"
                    + " @Delete(\"/items/{id}\") void delete(int id) { if (id == 0) throw new Conflict(\"busy\"); } }"};

    @Test void parametersAreBoundByNameAndType() throws Exception {
        Compile c = compile(API).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("7 a b [1, 2] DARK_BLUE ann",
                    InProcess.get("/api/echo/7?q=a+b&n=1&n=2&color=dark-blue").header("X-Who", "ann").send(h).text());
            assertEquals("fixed", InProcess.get("/api/echo/fixed").send(h).text());
            assertEquals("a b/c+d", InProcess.get("/api/name/a%20b%2Fc+d").send(h).text());
            var added = InProcess.post("/api/items").header("Content-Type", "application/json; charset=utf-8")
                    .body("[{\"name\":\"x\",\"count\":2}]").send(h);
            assertEquals("[{\"name\":\"x\",\"count\":2}]", added.text());
            assertEquals("application/json", added.header("Content-Type"));
            assertEquals(201, InProcess.put("/api/items").header("Content-Type", "application/json")
                    .body("{\"name\":\"x\",\"count\":2}").send(h).status());
            assertEquals(204, InProcess.delete("/api/items/1").send(h).status());
        }
    }

    @Test void aPrefixMayEndInASlash() throws Exception {
        Compile c = compile("@Controller(\"/api/\") public class Api { @Get(\"/x\") String x() { return \"x\"; } @Get(\"y\") String y() { return \"y\"; }"
                + " @Get String all() { return \"all\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("x", InProcess.get("/api/x").send(h).text());
            assertEquals("y", InProcess.get("/api/y").send(h).text());
            assertEquals("all", InProcess.get("/api/").send(h).text());
        }
    }

    @Test void clientMistakesGetAStatusAndNothingInternal() throws Exception {
        Compile c = compile(API).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(404, InProcess.get("/api/nothing").send(h).status());
            assertEquals(404, InProcess.get("/api/echo/7/").send(h).status());
            var wrongMethod = InProcess.request(Method.PATCH, "/api/items").send(h);
            assertEquals(405, wrongMethod.status());
            assertEquals("POST, PUT", wrongMethod.header("Allow"));
            assertEquals(400, InProcess.get("/api/echo/seven?color=red").send(h).status());
            assertEquals(400, InProcess.get("/api/echo/7").send(h).status());
            assertEquals(400, InProcess.get("/api/echo/7?color=green").send(h).status());
            assertEquals(400, InProcess.get("/api/name/%2e%2E").send(h).status());
            assertEquals(400, InProcess.get("/api/name/%ff").send(h).status());
            assertEquals(415, InProcess.post("/api/items").header("Content-Type", "text/plain").body("[]").send(h).status());
            var bad = InProcess.post("/api/items").header("Content-Type", "application/json")
                    .body("[{\"name\":\"secret-value\",\"count\":\"x\"}]").send(h);
            assertEquals(400, bad.status());
            assertEquals("application/problem+json", bad.header("Content-Type"));
            assertTrue(bad.text().contains("$[0].count"), bad.text());
            assertFalse(bad.text().contains("secret-value") || bad.text().contains("t.Item"), bad.text());
            var conflict = InProcess.delete("/api/items/0").send(h);
            assertEquals("{\"status\":409,\"detail\":\"busy\"}", conflict.text());
        }
    }

    @Test void jsonFollowsTheJson77Properties() throws Exception {
        Compile c = compile("public record Item(String firstName) { }",
                "@Controller public class Api { @Get Item one() { return new Item(\"a\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("json77.naming", "snake-case").start()) {
            assertEquals("{\"first_name\":\"a\"}", InProcess.get("/").send(app.get(Handler.class)).text());
        }
    }

    @Test void nativeImageHintsCoverTheTypesOfTheRoutes() throws Exception {
        Compile c = compile(API).expectSuccess();
        String hints = Files.readString(c.out.resolve("META-INF/native-image/summer/t.MainWiring/reflect-config.json"));
        assertTrue(hints.contains("\"t.Item\""), hints);
        assertFalse(hints.contains("java."), hints);
    }

    private static final String[] ERRORS = {
            "public class Missing extends Exception { private static final long serialVersionUID = 1L; public Missing(String m) { super(m); } }",
            "public class Gone extends Missing { private static final long serialVersionUID = 1L; public Gone() { super(\"gone\"); } }",
            "public record Failure(String why) { }",
            "@Controller public class Api {"
                    + " @Get(\"/missing\") String missing() throws Exception { throw new Missing(\"no such thing\"); }"
                    + " @Get(\"/gone\") String gone(Response r) throws Exception { r.status(201); r.body(\"half\"); throw new Gone(); }"
                    + " @Get(\"/boom\") String boom() { throw new IllegalStateException(\"internal\"); }"
                    + " @Get(\"/bad/{id}\") String bad(long id) { return \"\"; }"
                    + " @Catch NotFound missing(Missing e) { return new NotFound(e.getMessage()); } }",
            "@Component public class Errors {"
                    + " @Catch void gone(Gone e, Response response) { response.status(410); }"
                    + " @Catch Failure any(Exception e, io.github.b077as.summer.http.Request request, Response response) {"
                    + "   response.status(503); return new Failure(request.rawPath()); } }"};

    @Test void theClosestCatchAnswers() throws Exception {
        Compile c = compile(ERRORS).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("{\"status\":404,\"detail\":\"no such thing\"}", InProcess.get("/missing").send(h).text());
            var gone = InProcess.get("/gone").send(h);
            assertEquals(410, gone.status());
            assertEquals("", gone.text());
            var boom = InProcess.get("/boom").send(h);
            assertEquals(503, boom.status());
            assertEquals("{\"why\":\"/boom\"}", boom.text());
            // the framework's own errors are not an Exception to catch: they keep their status
            assertEquals(400, InProcess.get("/bad/x").send(h).status());
            assertEquals(404, InProcess.get("/nothing").send(h).status());
            assertEquals(405, InProcess.post("/boom").send(h).status());
        }
    }

    @Test void aCatchIsNotAskedAboutItsOwnFailure() throws Exception {
        Compile c = compile("@Controller public class Api { private int calls;"
                + " @Get(\"/calls\") String calls() { return calls + \"\"; }"
                + " @Get(\"/boom\") String boom() { throw new IllegalStateException(\"bug\"); }"
                + " @Get(\"/other\") String other() { throw new IllegalArgumentException(\"bug\"); }"
                + " @Catch NotFound again(IllegalStateException e) { calls++; throw e; }"
                + " @Catch NotFound another(IllegalArgumentException e) { calls++; throw new UnsupportedOperationException(); }"
                + " @Catch NotFound last(UnsupportedOperationException e) { return new NotFound(\"last\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(500, InProcess.get("/boom").send(h).status());
            assertEquals("1", InProcess.get("/calls").send(h).text());
            assertEquals(404, InProcess.get("/other").send(h).status(), "what it throws can still be caught by another");
            assertEquals("2", InProcess.get("/calls").send(h).text());
        }
    }

    @Test void theFrameworksErrorsCanBeCaughtByName() throws Exception {
        Compile c = compile("@Controller public class Api { @Get(\"/a\") void a() { }"
                + " @Catch void all(HttpError e, Response response) { response.status(e.status()); response.text(\"mine\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var notFound = InProcess.get("/nothing").send(h);
            assertEquals(404, notFound.status());
            assertEquals("mine", notFound.text());
            var wrongMethod = InProcess.post("/a").send(h);
            assertEquals(405, wrongMethod.status());
            assertEquals("GET", wrongMethod.header("Allow"));
        }
    }

    @Test void theApplicationCanWriteEveryErrorItsOwnWay() throws Exception {
        Compile c = compile("public record ApiError(int code, String message) { }",
                "public class OutOfStock extends RuntimeException { private static final long serialVersionUID = 1L; }",
                "public class Busy extends HttpError { private static final long serialVersionUID = 1L;"
                        + " public Busy() { super(io.github.b077as.summer.http.Status.SERVICE_UNAVAILABLE, \"later\"); }"
                        + " @Override public java.util.Map<String, String> headers() { return java.util.Map.of(\"Retry-After\", \"7\"); } }",
                "@Controller public class Api { @Get(\"/busy\") void busy() { throw new Busy(); }"
                        + " @Get(\"/stock\") void stock() { throw new OutOfStock(); } }",
                "@Component public class Errors { @Catch Conflict stock(OutOfStock e) { return new Conflict(\"none left\"); }"
                        + " @Catch ApiError known(HttpError e, Response response) { response.status(e.status());"
                        + " return new ApiError(e.status().code(), e.getMessage()); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var busy = InProcess.get("/busy").send(h);
            assertEquals("{\"code\":503,\"message\":\"later\"}", busy.text());
            assertEquals("7", busy.header("Retry-After"), "the headers of the error, whoever writes it");
            var stock = InProcess.get("/stock").send(h);
            assertEquals(409, stock.status());
            assertEquals("{\"code\":409,\"message\":\"none left\"}", stock.text(), "translated, then written like the others");
            assertEquals("{\"code\":404,\"message\":\"no such resource\"}", InProcess.get("/nothing").send(h).text());
        }
    }

    @Test void aMethodThatTranslatesItsOwnKindEnds() throws Exception {
        Compile c = compile("@Controller public class Api { @Get(\"/a\") void a() { throw new Conflict(\"x\"); } }",
                "@Component public class Errors { @Catch NotFound all(HttpError e) { return new NotFound(\"was \" + e.status().code()); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            var answer = InProcess.get("/a").send(app.get(Handler.class));
            assertEquals("{\"status\":404,\"detail\":\"was 409\"}", answer.text());
        }
    }

    @Test void whatNothingAnswersSaysNothingAboutItself() throws Exception {
        Compile c = compile("@Controller public class Api { @Get(\"/boom\") String boom(Response response) {"
                + " response.header(\"Set-Cookie\", \"a=1\"); response.header(\"Set-Cookie\", \"b=2\"); response.header(\"Cache-Control\", \"max-age=60\");"
                + " throw new IllegalStateException(\"db password is 123\"); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("web.cors.origins", "https://app.example").start()) {
            var answer = InProcess.get("/boom").header("Origin", "https://app.example").send(app.get(Handler.class));
            assertEquals(500, answer.status());
            assertEquals("{\"status\":500,\"detail\":\"something went wrong\"}", answer.text());
            assertEquals("application/problem+json", answer.header("Content-Type"));
            assertNull(answer.header("Set-Cookie"), "what the route had set is gone");
            assertNull(answer.header("Cache-Control"));
            assertEquals("nosniff", answer.header("X-Content-Type-Options"));
            assertEquals("https://app.example", answer.header("Access-Control-Allow-Origin"), "the other origin can read it");
        }
    }

    @Test void catchMistakesFailTheBuild() throws Exception {
        String api = "@Controller public class A { @Get void one() { } }";
        fails("say which status", api, "@Component public class E { @Catch String no(Exception e) { return \"\"; } }");
        fails("needs a parameter for the exception", api, "@Component public class E { @Catch NotFound no() { return null; } }");
        fails("takes one exception", api, "@Component public class E { @Catch NotFound no(Exception e, String s) { return null; } }");
        fails("takes one exception", api, "@Component public class E { @Catch NotFound no(Error e) { return null; } }");
        fails("two @Catch methods for Exception", api, "@Component public class E { @Catch NotFound a(Exception e) { return null; }"
                + " @Catch NotFound b(Exception e) { return null; } }");
        fails("either a route or a @Catch", "@Controller public class A { @Get @Catch NotFound no(Exception e) { return null; } }");
        fails("belong in a @Controller or a @Component", api,
                "@Module public class M { @Provide static String s() { return \"\"; } @Catch NotFound no(Exception e) { return null; } }");
        fails("has no @Controller", "@Component public class E { @Catch NotFound no(Exception e) { return null; } }");
    }

    private void fails(String message, String... sources) throws IOException, Exception {
        Compile c = compile(sources);
        assertFalse(c.ok, "expected a failed build");
        assertTrue(c.errors().contains(message), () -> "expected '" + message + "':\n" + c.errors());
    }

    @Test void socketsAreWiredAndServed() throws Exception {
        Compile c = compile("@Socket(\"/chat\") public class Chat implements io.github.b077as.summer.http.SocketHandler {"
                        + " @Override public void message(io.github.b077as.summer.http.WebSocket s, String text) throws java.io.IOException {"
                        + " s.send(\"echo \" + text); } }",
                "@Controller public class Feed { @Get(\"/events\") void events(Response response) {"
                        + " response.events(events -> { events.send(\"one\"); events.send(\"tick\", \"two\\nlines\"); }); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start();
             var server = io.github.b077as.summer.http.HttpServer.start(
                     io.github.b077as.summer.http.ServerConfig.builder().host("127.0.0.1").port(0).build(), app.get(Handler.class))) {
            try (var feed = new java.net.Socket("127.0.0.1", server.port())) {
                feed.getOutputStream().write("GET /events HTTP/1.0\r\nHost: t\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                String answer = new String(feed.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(answer.contains("content-type: text/event-stream"), answer);
                assertTrue(answer.endsWith("\r\n\r\ndata: one\n\nevent: tick\ndata: two\ndata: lines\n\n"), answer);
            }
            try (var socket = new java.net.Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(("GET /chat HTTP/1.1\r\nHost: t\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                var in = socket.getInputStream();
                StringBuilder head = new StringBuilder();
                while (!head.toString().endsWith("\r\n\r\n")) head.append((char) in.read());
                assertTrue(head.toString().startsWith("HTTP/1.1 101 "), head.toString());
                socket.getOutputStream().write(new byte[] {(byte) 0x81, (byte) 0x82, 0, 0, 0, 0, 'h', 'i'});   // masked with zeros
                assertEquals("\u0081\u0007echo hi", new String(in.readNBytes(9), java.nio.charset.StandardCharsets.ISO_8859_1));
            }
        }
    }

    @Test void topicsAreRegisteredOnTheStompEndpoint() throws Exception {
        String app = "@io.github.b077as.summer.core.Use(io.github.b077as.summer.stomp.Stomp.class) @io.github.b077as.summer.core.Component public class Libs { }";
        Compile c = compile(app, "public record Chat(String text) { }",
                "@io.github.b077as.summer.core.Component public class Talk {"
                        + " @io.github.b077as.summer.stomp.Topic(\"/app/chat\") void chat(Chat chat) { } }").expectSuccess();
        try (Container started = c.app("t.MainWiring").start()) {
            started.get(Handler.class);
            var stomp = started.get(io.github.b077as.summer.stomp.Stomp.class);
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> stomp.on("/app/chat", String.class, (message, request) -> { }), "the @Topic method is registered");
        }
        fails("add @Use", "@io.github.b077as.summer.core.Component public class Talk {"
                + " @io.github.b077as.summer.stomp.Topic(\"/app/x\") void x(String s) { } }");
        fails("only the server publishes to", app, "@io.github.b077as.summer.core.Component public class Talk {"
                + " @io.github.b077as.summer.stomp.Topic(\"/topic/x\") void x(String s) { } }");
        fails("needs a parameter for the message", app, "@io.github.b077as.summer.core.Component public class Talk {"
                + " @io.github.b077as.summer.stomp.Topic(\"/app/x\") void x() { } }");
    }

    @Test void socketMistakesFailTheBuild() throws Exception {
        fails("must implement SocketHandler", "@Socket(\"/a\") public class A { }");
        fails("no variables", "@Socket(\"/a/{x}\") public class A implements io.github.b077as.summer.http.SocketHandler { }");
        fails("either a @Controller or a @Socket", "@Controller @Socket(\"/a\") public class A implements io.github.b077as.summer.http.SocketHandler {"
                + " @Get void one() { } }");
        fails("only work in a @Controller", "@Socket(\"/a\") public class A implements io.github.b077as.summer.http.SocketHandler {"
                + " @Get void one() { } }");
        fails("two routes for GET /a", "@Controller public class C { @Get(\"/a\") void one() { } }",
                "@Socket(\"/a\") public class A implements io.github.b077as.summer.http.SocketHandler { }");
    }

    @Test void routeMistakesFailTheBuild() throws Exception {
        fails("two routes for GET /a/{y}", "@Controller public class A { @Get(\"/a/{x}\") void one(String x) { }"
                + " @Get(\"/a/{y}\") void two(String y) { } }");
        fails("path variable {id} has no parameter", "@Controller public class A { @Get(\"/{id}\") void one(long key) { } }");
        fails("GET has no body", "public record B(int x) { }", "@Controller public class A { @Get void one(B b) { } }");
        fails("only one parameter can be the body", "public record B(int x) { }",
                "@Controller public class A { @Post void one(B a, B b) { } }");
        fails("only work in a @Controller", "@Component public class A { @Get void one() { } }");
        fails("has no @Get", "@Controller public class A { }");
        fails("either plain text or exactly {name}", "@Controller public class A { @Get(\"/a-{id}\") void one() { } }");
        fails("must be a visible instance method", "@Controller public class A { @Get private void one() { } }");
        fails("take Response as a parameter", "@Controller public class A { @Get Response one() { return null; } }");
        fails("keep one of the two", "@Controller public class A { @Get void one() { } }",
                "@Component public class H implements io.github.b077as.summer.http.Handler {"
                        + " public void handle(io.github.b077as.summer.http.Exchange e) { } }");
    }
}
