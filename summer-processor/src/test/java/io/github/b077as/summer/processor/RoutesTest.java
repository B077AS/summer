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

    private void fails(String message, String... sources) throws IOException, Exception {
        Compile c = compile(sources);
        assertFalse(c.ok, "expected a failed build");
        assertTrue(c.errors().contains(message), () -> "expected '" + message + "':\n" + c.errors());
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
