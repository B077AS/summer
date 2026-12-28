package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Forms, cookies, validation, resolvers, filters and the {@code web.*} features, through a generated application. */
class WebFeaturesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.http.*; ";

    private Compile compile(String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of("@App public class Main { }"));
        for (String s : sources) all.add(IMPORTS + s);
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
    }

    private static InProcess.Call json(String target, String body) {
        return InProcess.post(target).header("Content-Type", "application/json").body(body);
    }

    // ------------------------------------------------------------------ validation

    private static final String[] VALIDATION = {
            "public record Tag(@Length(min = 2) String name) { }",
            "public record User(@Length(min = 3, max = 10) String name, @Email String email, @Range(min = 18, max = 120) Integer age,"
                    + " Optional<@Length(max = 5) String> bio, List<Tag> tags, @Length(max = 3) @Pattern(\"[a-z]+\") String code,"
                    + " @Range(min = 0) int score, List<@Length(max = 2) String> words) { }",
            "public record Node(String id, Optional<Node> next) { }",
            "@Controller public class Api {"
                    + " @Post(\"/users\") String add(User user) { return \"ok\"; }"
                    + " @Post(\"/nodes\") String node(Node node) { return \"ok\"; }"
                    + " @Post(\"/many\") String many(List<Tag> tags) { return \"ok\"; }"
                    + " @Get(\"/page\") String page(Optional<@Range(min = 1) Integer> page, @Range(max = 100) int size) { return page + \" \" + size; } }"};

    @Test void constraintsAreCheckedAllTheWayDown() throws Exception {
        try (Container app = compile(VALIDATION).expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String good = "{\"name\":\"anna\",\"email\":\"a@b.se\",\"age\":30,\"tags\":[{\"name\":\"ab\"}],\"code\":\"abc\",\"score\":1,\"words\":[\"a\"]}";
            assertEquals("ok", json("/users", good).send(h).text());

            var bad = json("/users", "{\"name\":\"an\",\"email\":\"nope\",\"age\":7,\"bio\":\"toolongbio\",\"tags\":[{\"name\":\"a\"},{}],"
                    + "\"code\":\"ab1\",\"score\":-1,\"words\":[\"ok\",\"long\"]}").send(h);
            assertEquals(400, bad.status(), bad.text());
            for (String field : List.of("name", "email", "age", "bio", "tags[0].name", "tags[1].name", "code", "score", "words[1]")) {
                assertTrue(bad.text().contains("\"field\":\"" + field + "\""), field + " in " + bad.text());
            }
            assertTrue(bad.text().contains("\"required\""), bad.text());

            var empty = json("/users", "{}").send(h);
            assertTrue(empty.text().contains("\"field\":\"name\",\"message\":\"required\""), empty.text());
            assertFalse(empty.text().contains("\"bio\""), empty.text());

            assertEquals("ok", json("/nodes", "{\"id\":\"a\",\"next\":{\"id\":\"b\"}}").send(h).text());
            assertTrue(json("/nodes", "{\"id\":\"a\",\"next\":{}}").send(h).text().contains("next.id"));
            assertTrue(json("/many", "[{\"name\":\"a\"}]").send(h).text().contains("[0].name"));
            assertEquals(200, InProcess.get("/page?size=10").send(h).status());
            assertEquals(400, InProcess.get("/page?size=101").send(h).status());
            assertEquals(400, InProcess.get("/page?size=1&page=0").send(h).status());
        }
    }

    @Test void noConstraintIsSilentlyLeftOut() throws Exception {
        Compile c = compile("public record Item(@Length(max = 3) String code) { }",
                "public record Paged<T>(List<T> items, Optional<T> one) { }",
                "public record Holder<T>(T held) { }",
                "public class Base<T> { private T inner; public T getInner() { return inner; } public void setInner(T i) { inner = i; } }",
                "public class Sub extends Base<Item> { }",
                "public record Arrays(@Length(max = 3) String[] words, String @Length(max = 2) [] few, Item[] items, @Range(max = 5) int[] numbers) { }",
                "public record Maps(Map<@Length(max = 3) String, Item> named) { }",
                "@Controller public class Api {"
                        + " @Post(\"/paged\") String paged(Paged<Item> it) { return \"ok\"; }"
                        + " @Post(\"/short\") String shorter(Holder<@Length(max = 3) String> it) { return \"ok\"; }"
                        + " @Post(\"/any\") String any(Holder<String> it) { return \"ok\"; }"
                        + " @Post(\"/sub\") String sub(Sub it) { return \"ok\"; }"
                        + " @Post(\"/arrays\") String arrays(Arrays it) { return \"ok\"; }"
                        + " @Post(\"/maps\") String maps(Maps it) { return \"ok\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String[][] cases = {
                    {"/paged", "{\"items\":[{\"code\":\"abc\"}],\"one\":{\"code\":\"abc\"}}", null},
                    {"/paged", "{\"items\":[{\"code\":\"abcd\"}]}", "items[0].code"},
                    {"/paged", "{\"items\":[],\"one\":{\"code\":\"abcd\"}}", "one.code"},
                    {"/short", "{\"held\":\"abc\"}", null},
                    {"/short", "{\"held\":\"abcd\"}", "held"},
                    {"/any", "{\"held\":\"abcd\"}", null},
                    {"/sub", "{\"inner\":{\"code\":\"abc\"}}", null},
                    {"/sub", "{\"inner\":{\"code\":\"abcd\"}}", "inner.code"},
                    {"/arrays", "{\"words\":[\"abc\"],\"few\":[\"abcd\",\"b\"],\"items\":[{\"code\":\"a\"}],\"numbers\":[5]}", null},
                    {"/arrays", "{\"words\":[\"abcd\"],\"few\":[],\"items\":[],\"numbers\":[]}", "words[0]"},
                    {"/arrays", "{\"words\":[],\"few\":[\"a\",\"b\",\"c\"],\"items\":[],\"numbers\":[]}", "few"},
                    {"/arrays", "{\"words\":[],\"few\":[],\"items\":[{\"code\":\"abcd\"}],\"numbers\":[]}", "items[0].code"},
                    {"/arrays", "{\"words\":[],\"few\":[],\"items\":[],\"numbers\":[1,6]}", "numbers[1]"},
                    {"/maps", "{\"named\":{\"abc\":{\"code\":\"abc\"}}}", null},
                    {"/maps", "{\"named\":{\"abcd\":{\"code\":\"abc\"}}}", "named"},
                    {"/maps", "{\"named\":{\"abc\":{\"code\":\"abcd\"}}}", "named.code"},
            };
            for (String[] one : cases) {
                var result = json(one[0], one[1]).send(h);
                assertEquals(one[2] == null ? 200 : 400, result.status(), one[0] + one[1] + " " + result.text());
                if (one[2] != null) assertTrue(result.text().contains("\"field\":\"" + one[2] + "\""), one[1] + " " + result.text());
            }
        }
    }

    /** Behind a sealed type, on a getter or a setter, inside a generic type of a generic type, and in a public field. */
    @Test void constraintsHoldWhereverTheyAreWritten() throws Exception {
        String json = "import io.github.b077as.json.annotation.*; ";
        Compile c = compile("public record Item(@Length(max = 3) String code) { }",
                "public sealed interface Shape permits Circle, Square { }",
                "public record Circle(@Range(max = 5) int radius, Optional<Shape> inside) implements Shape { }",
                "public final class Square implements Shape { private @Length(max = 3) String name; public String getName() { return name; } }",
                "public record Drawing(List<Shape> shapes) { }",
                "public sealed interface Result<T, E> { record Ok<E, T>(T value) implements Result<T, E> { }"
                        + " record Bad<A, B, C>(B error) implements Result<A, B> { } record None(Item item) implements Result<String, String> { } }",
                json + "@JsonSubTypes(@JsonSubTypes.Type(value = Dog.class, name = \"dog\")) public interface Animal { }",
                "public record Dog(@Length(max = 3) String name) implements Animal { }",
                "public record Box<T>(T held) { }",
                "public record Shelf<T>(List<Box<@Length(max = 3) T>> boxes) { }",
                "public class Bean { private String got; private String set; public Item open;"
                        + " public @Length(max = 3) String getGot() { return got; } public String getSet() { return set; }"
                        + " public void setSet(@Length(max = 3) String s) { set = s; } }",
                "@Controller public class Api {"
                        + " @Post(\"/shape\") String shape(Shape it) { return \"ok\"; }"
                        + " @Post(\"/drawing\") String drawing(Drawing it) { return \"ok\"; }"
                        + " @Post(\"/result\") String result(Result<Item, @Length(max = 3) String> it) { return \"ok\"; }"
                        + " @Post(\"/animal\") String animal(Animal it) { return \"ok\"; }"
                        + " @Post(\"/shelf\") String shelf(Shelf<String> it) { return \"ok\"; }"
                        + " @Post(\"/bean\") String bean(Bean it) { return \"ok\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            String[][] cases = {
                    {"/shape", "{\"type\":\"Circle\",\"radius\":5}", null},
                    {"/shape", "{\"type\":\"Circle\",\"radius\":6}", "radius"},
                    {"/shape", "{\"type\":\"Circle\",\"radius\":5,\"inside\":{\"type\":\"Square\",\"name\":\"abcd\"}}", "inside.name"},
                    {"/drawing", "{\"shapes\":[{\"type\":\"Square\",\"name\":\"abc\"}]}", null},
                    {"/drawing", "{\"shapes\":[{\"type\":\"Square\"}]}", "shapes[0].name"},
                    {"/result", "{\"type\":\"Ok\",\"value\":{\"code\":\"abc\"}}", null},
                    {"/result", "{\"type\":\"Ok\",\"value\":{\"code\":\"abcd\"}}", "value.code"},
                    {"/result", "{\"type\":\"Bad\",\"error\":\"abcd\"}", "error"},
                    {"/animal", "{\"type\":\"dog\",\"name\":\"abcd\"}", "name"},
                    {"/shelf", "{\"boxes\":[{\"held\":\"abc\"}]}", null},
                    {"/shelf", "{\"boxes\":[{\"held\":\"abcd\"}]}", "boxes[0].held"},
                    {"/bean", "{\"got\":\"abc\",\"set\":\"abc\",\"open\":{\"code\":\"abc\"}}", null},
                    {"/bean", "{\"got\":\"abcd\",\"set\":\"abc\",\"open\":{\"code\":\"abc\"}}", "got"},
                    {"/bean", "{\"got\":\"abc\",\"set\":\"abcd\",\"open\":{\"code\":\"abc\"}}", "set"},
                    {"/bean", "{\"got\":\"abc\",\"set\":\"abc\",\"open\":{\"code\":\"abcd\"}}", "open.code"},
            };
            for (String[] one : cases) {
                var result = json(one[0], one[1]).send(h);
                assertEquals(one[2] == null ? 200 : 400, result.status(), one[0] + one[1] + " " + result.text());
                if (one[2] != null) assertTrue(result.text().contains("\"field\":\"" + one[2] + "\""), one[1] + " " + result.text());
            }
        }
    }

    @Test void aConstraintNothingCouldCheckDoesNotBuild() throws Exception {
        for (String[] wrong : new String[][] {
                {"public class B { private Item item; public String show() { return \"\" + item; } }", "B.item has a constraint but no getter"},
                {"public class B { private @Length(max = 3) String s; public Optional<String> getS() { return Optional.ofNullable(s); } }",
                        "B.s has a constraint but no getter"},
                {"public class B { private String s; public String getS() { return s; } public void setOther(@Length(max = 3) String o) { s = o; } }",
                        "B.setOther has a constraint and no field"}}) {
            Compile c = compile("public record Item(@Length(max = 3) String code) { }", wrong[0], "@Controller public class A { @Post void one(B b) { } }");
            assertFalse(c.ok);
            assertTrue(c.errors().contains("ERROR A.java:2") && c.errors().contains(wrong[1]), c.errors());
        }
        Compile config = compile("@Config(\"x\") public record C(@Range(min = 1) int size) { }");
        assertFalse(config.ok);
        assertTrue(config.errors().contains("nothing checks this one"), config.errors());
    }

    /** json77 never fills these in, so a request that had to hold them could not be made. */
    @Test void whatNoRequestCanHoldIsNotRequired() throws Exception {
        String json = "import io.github.b077as.json.annotation.*; ";
        Compile c = compile(json + "public interface Secret { @JsonIgnore String hash(); }",
                json + "public record Account(String name, String hash, @JsonIgnore String note,"
                        + " @JsonProperty(access = JsonProperty.Access.READ_ONLY) String id) implements Secret { }",
                "@Controller public class A { @Post(\"/a\") String a(Account it) { return it.name(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("ann", json("/a", "{\"name\":\"ann\"}").send(h).text());
            assertEquals(400, json("/a", "{}").send(h).status());
        }
    }

    @Test void constraintsOnTheWrongTypeFailTheBuild() throws Exception {
        for (String[] wrong : new String[][] {
                {"@Range(min = 1) String a", "@Range applies to numbers"},
                {"@Email Integer a", "apply to strings"},
                {"@Length(max = 1) int a", "do not apply"},
                {"@Length(max = 1) Optional<String> a", "write it inside"},
                {"@Length(max = 1) Map<String, String> a", "@Length applies to"},
                {"@Pattern(\"(\") String a", "@Pattern:"}}) {
            Compile c = compile("public record B(" + wrong[0] + ") { }", "@Controller public class A { @Post void one(B b) { } }");
            assertFalse(c.ok);
            assertTrue(c.errors().contains(wrong[1]), c.errors());
        }
    }

    // ------------------------------------------------------------------ resolvers, filters, cookies, forms

    private static final String[] EXTRAS = {
            "public record Tenant(String name) { }",
            "@Component public class Tenants implements Resolver<Tenant> {"
                    + " public Tenant resolve(Call call) { return new Tenant(call.header(\"X-Tenant\")); } }",
            "@Component @Order(2) public class Second implements Filter {"
                    + " public void filter(Exchange e, Filter.Next next) throws Exception { e.response().header(\"X-Order\", \"second\"); next.proceed(); } }",
            "@Component @Order(1) public class First implements Filter {"
                    + " public void filter(Exchange e, Filter.Next next) throws Exception {"
                    + "   if (e.request().headers().contains(\"X-Stop\")) throw new Unauthorized(\"stopped\");"
                    + "   e.response().header(\"X-Order\", \"first\"); next.proceed();"
                    + "   e.response().header(\"X-Status\", String.valueOf(e.response().status())); } }",
            "@Controller public class Api {"
                    + " @Get(\"/tenant\") String tenant(Tenant tenant) { return tenant.name(); }"
                    + " @Get(\"/cookie\") String cookie(@Cookie(\"sid\") String sid, @Cookie(\"theme\") Optional<String> theme, Response response) {"
                    + "   SetCookie.of(\"sid\", sid).addTo(response); return sid + theme.orElse(\"-\"); }"
                    + " @Post(\"/upload\") String upload(Upload file, Form form) {"
                    + "   return file.filename() + \" \" + file.contentType() + \" \" + new String(file.bytes()) + \" \" + form.field(\"title\").orElse(\"-\"); }"
                    + " @Post(\"/form\") String form(Form form) { return form.fields(\"a\").toString(); } }"};

    private static final String MULTIPART = "--XX\r\nContent-Disposition: form-data; name=\"title\"\r\n\r\nhello\r\n"
            + "--XX\r\nContent-Disposition: form-data; name=\"file\"; filename=\"..\\..\\a.txt\"\r\nContent-Type: text/plain\r\n\r\n"
            + "line1\r\nline2\r\n--XX--\r\n";

    private static InProcess.Call multipart(String body) {
        return InProcess.post("/upload").header("Host", "app.test").header("Content-Type", "multipart/form-data; boundary=XX").body(body);
    }

    @Test void resolversFiltersCookiesAndForms() throws Exception {
        try (Container app = compile(EXTRAS).expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var tenant = InProcess.get("/tenant").header("X-Tenant", "acme").send(h);
            assertEquals("acme", tenant.text());
            assertEquals(List.of("first", "second"), tenant.headers().all("X-Order"));
            assertEquals("200", tenant.header("X-Status"));
            assertEquals("404", InProcess.get("/nothing").send(h).header("X-Status"));
            var stopped = InProcess.get("/tenant").header("X-Stop", "1").send(h);
            assertEquals(401, stopped.status());
            assertEquals("application/problem+json", stopped.header("Content-Type"));

            var cookie = InProcess.get("/cookie").header("Cookie", "a=1; sid=abc; theme=\"dark\"").send(h);
            assertEquals("abcdark", cookie.text());
            assertEquals("sid=abc; Path=/; Secure; HttpOnly; SameSite=Lax", cookie.header("Set-Cookie"));
            assertEquals(400, InProcess.get("/cookie").send(h).status());

            assertEquals("a.txt text/plain line1\r\nline2 hello", multipart(MULTIPART).send(h).text());
            for (String broken : new String[] {"", "--XX", "junk" + MULTIPART, MULTIPART.replace("--XX--", "--XX"),
                    MULTIPART + "trailing", "--XX\r\nno colon\r\n\r\nx\r\n--XX--", "--XX\r\nContent-Type: a/b\r\n\r\nx\r\n--XX--"}) {
                assertEquals(400, multipart(broken).send(h).status(), broken);
            }
            assertEquals("[1, 2 3]", InProcess.post("/form").header("Content-Type", "application/x-www-form-urlencoded")
                    .body("a=1&a=2+3").send(h).text());
            assertEquals(415, InProcess.post("/form").header("Content-Type", "application/json").body("{}").send(h).status());
            // sent without escaping: U+0142 once became "B", its low byte
            assertEquals("[\u0142 \ud83d\ude00\u00e9/]", InProcess.post("/form").header("Content-Type", "application/x-www-form-urlencoded")
                    .body("a=\u0142+\ud83d\ude00\u00e9%2F").send(h).text());
            for (byte[] bad : new byte[][] {{'a', '=', (byte) 0xff}, "a=%\uff14\uff11".getBytes(StandardCharsets.UTF_8), "a=%4".getBytes(StandardCharsets.UTF_8)}) {
                assertEquals(400, InProcess.post("/form").header("Content-Type", "application/x-www-form-urlencoded").body(bad).send(h).status());
            }

            // another site can submit a form without asking the browser first
            assertEquals(200, multipart(MULTIPART).header("Origin", "https://app.test").send(h).status());
            assertEquals(403, multipart(MULTIPART).header("Origin", "https://evil.test").send(h).status());
            assertEquals(403, multipart(MULTIPART).header("Origin", "null").send(h).status());
            assertEquals(403, multipart(MULTIPART).header("Sec-Fetch-Site", "cross-site").send(h).status());
        }
    }

    @Test void multipartSurvivesRandomDamage() throws Exception {
        try (Container app = compile(EXTRAS).expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            Random random = new Random(1);
            byte[] original = MULTIPART.getBytes(StandardCharsets.UTF_8);
            for (int round = 0; round < 20_000; round++) {
                byte[] damaged = java.util.Arrays.copyOf(original, 1 + random.nextInt(original.length));
                for (int i = random.nextInt(4); i >= 0; i--) damaged[random.nextInt(damaged.length)] = (byte) "-\r\n\";=X\0a\u00ff".charAt(random.nextInt(10));
                int status = InProcess.post("/upload").header("Content-Type", "multipart/form-data; boundary=XX").body(damaged).send(h).status();
                assertTrue(status == 200 || status == 400, "round " + round + " gave " + status);
            }
        }
    }

    // ------------------------------------------------------------------ web.* properties

    private static final String[] PLAIN = {
            "@Controller public class Api {"
                    + " @Get(\"/big\") String big() { return \"abc\".repeat(1000); }"
                    + " @Post(\"/big\") String post() { return \"\"; }"
                    + " @Get(\"/who\") String who(Client client) { return client.address() + \" \" + client.scheme() + \" \" + client.host(); } }"};

    @Test void corsAnswersOnlyTheNamedOrigins() throws Exception {
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.cors.origins", "https://ok.test")
                .property("web.cors.credentials", "true").start()) {
            Handler h = app.get(Handler.class);
            var preflight = InProcess.request(Method.OPTIONS, "/big").header("Origin", "https://ok.test")
                    .header("Access-Control-Request-Method", "POST").send(h);
            assertEquals(204, preflight.status());
            assertEquals("https://ok.test", preflight.header("Access-Control-Allow-Origin"));
            assertEquals("true", preflight.header("Access-Control-Allow-Credentials"));
            assertTrue(preflight.header("Access-Control-Allow-Methods").contains("POST"));
            var refused = InProcess.request(Method.OPTIONS, "/big").header("Origin", "https://ok.test.evil")
                    .header("Access-Control-Request-Method", "POST").send(h);
            assertEquals(403, refused.status());
            assertEquals(null, refused.header("Access-Control-Allow-Origin"));
            var error = InProcess.get("/nothing").header("Origin", "https://ok.test").send(h);
            assertEquals("https://ok.test", error.header("Access-Control-Allow-Origin"));
        }
    }

    @Test void compressionWhenAskedFor() throws Exception {
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.compression.enabled", "true").start()) {
            Handler h = app.get(Handler.class);
            var packed = InProcess.get("/big").header("Accept-Encoding", "br, gzip").send(h);
            assertEquals("gzip", packed.header("Content-Encoding"));
            assertEquals(3000, new GZIPInputStream(new ByteArrayInputStream(packed.body())).readAllBytes().length);
            assertEquals(null, InProcess.get("/big").header("Accept-Encoding", "gzip;q=0").send(h).header("Content-Encoding"));
            assertEquals(null, InProcess.get("/big").send(h).header("Content-Encoding"));
        }
    }

    @Test void forwardedHeadersCountOnlyFromATrustedProxy() throws Exception {
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.forwarded.trusted", "10.0.0.0/8").start()) {
            Handler h = app.get(Handler.class);
            var proxy = new InetSocketAddress(InetAddress.getByAddress(new byte[] {10, 0, 0, 1}), 5);
            var stranger = new InetSocketAddress(InetAddress.getByAddress(new byte[] {8, 8, 8, 8}), 5);
            assertEquals("1.2.3.4 https real.test", InProcess.get("/who").from(proxy).header("Host", "inner")
                    .header("X-Forwarded-For", "6.6.6.6, 1.2.3.4, 10.0.0.2").header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Host", "real.test").send(h).text());
            assertEquals("10.0.0.1 http inner", InProcess.get("/who").from(proxy).header("Host", "inner")
                    .header("X-Forwarded-For", "not-an-address").send(h).text());
            assertEquals("8.8.8.8 http inner", InProcess.get("/who").from(stranger).header("Host", "inner")
                    .header("X-Forwarded-For", "1.2.3.4").header("X-Forwarded-Proto", "https").send(h).text());
        }
    }

    @Test void unknownWebPropertiesStopTheStart() throws Exception {
        Compile c = compile(PLAIN).expectSuccess();
        for (String[] wrong : new String[][] {{"web.cors.orgins", "x"}, {"web.compression.enabled", "yes"}, {"web.static.dir", "no-such-dir"}}) {
            var builder = c.app("t.MainWiring").property(wrong[0], wrong[1]);
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, builder::start, wrong[0]);
        }
    }

    // ------------------------------------------------------------------ a front end of its own: React, Vue

    private Path frontEnd() throws IOException {
        Path site = Files.createDirectories(dir.resolve("dist"));
        Files.createDirectories(site.resolve("assets"));
        Files.writeString(site.resolve("index.html"), "<!doctype html><div id=root></div>");
        Files.writeString(site.resolve("assets/app-1a2b.js"), "let x = 1;\n".repeat(500));
        Files.writeString(site.resolve("assets/tiny.js"), "1");
        return site;
    }

    private static InProcess.Call browser(String target) {
        return InProcess.get(target).header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8");
    }

    @Test void anAddressOfTheFrontEndOpensItAndNothingElseDoes() throws Exception {
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.static.dir", frontEnd().toString())
                .property("web.spa", "true").start()) {
            Handler h = app.get(Handler.class);
            for (String path : List.of("/users/5", "/a/b/c", "/", "/users/5?tab=1")) {
                var page = browser(path).send(h);
                assertEquals(200, page.status(), path);
                assertTrue(page.text().contains("id=root"), path);
                assertEquals("no-cache", page.header("Cache-Control"), path);
            }
            // where only a POST route is, a browser gets the page too, and a program is told as before
            assertEquals("abc".repeat(1000), browser("/big").send(h).text());
            assertEquals(404, InProcess.get("/users/5").send(h).status());
            assertEquals(404, InProcess.get("/users/5").header("Accept", "application/json").send(h).status());
            assertEquals(404, browser("/assets/old-9f8e.js").send(h).status(), "a file that is gone is not the page");
            assertEquals(404, InProcess.post("/users/5").header("Accept", "text/html").send(h).status());
            assertEquals(400, browser("/users/../x").send(h).status());

            var hashed = InProcess.get("/assets/app-1a2b.js").send(h);
            assertEquals("public, max-age=31536000, immutable", hashed.header("Cache-Control"));
        }
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.static.dir", frontEnd().toString()).start()) {
            Handler h = app.get(Handler.class);
            assertEquals(404, browser("/users/5").send(h).status(), "only when asked for");
            assertEquals("no-cache", InProcess.get("/assets/app-1a2b.js").send(h).header("Cache-Control"));
        }
        var builder = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.static.immutable", "/assets/*");
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, builder::start);
    }

    @Test void staticFilesAreSentCompressed() throws Exception {
        Path site = frontEnd();
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.static.dir", site.toString()).start()) {
            Handler h = app.get(Handler.class);
            var plain = InProcess.get("/assets/app-1a2b.js").send(h);
            assertEquals(null, plain.header("Content-Encoding"));
            assertEquals("Accept-Encoding", plain.header("Vary"));
            var packed = InProcess.get("/assets/app-1a2b.js").header("Accept-Encoding", "gzip, br").send(h);
            assertEquals("gzip", packed.header("Content-Encoding"));
            assertEquals(5500, new GZIPInputStream(new ByteArrayInputStream(packed.body())).readAllBytes().length);
            assertFalse(packed.header("ETag").equals(plain.header("ETag")));
            assertEquals(304, InProcess.get("/assets/app-1a2b.js").header("Accept-Encoding", "gzip")
                    .header("If-None-Match", packed.header("ETag")).send(h).status());
            var part = InProcess.get("/assets/app-1a2b.js").header("Accept-Encoding", "gzip").header("Range", "bytes=0-2").send(h);
            assertEquals("let", part.text());
            assertEquals(null, part.header("Content-Encoding"));
            assertEquals(null, InProcess.get("/assets/tiny.js").header("Accept-Encoding", "gzip").send(h).header("Content-Encoding"));

            // what the build made is preferred, unless the file has changed since
            Files.writeString(site.resolve("assets/app-1a2b.js.br"), "made by the build");
            var made = InProcess.get("/assets/app-1a2b.js").header("Accept-Encoding", "gzip, br").send(h);
            assertEquals("br", made.header("Content-Encoding"));
            assertEquals("made by the build", made.text());
            assertEquals("text/javascript; charset=utf-8", made.header("Content-Type"));
            Files.setLastModifiedTime(site.resolve("assets/app-1a2b.js.br"), java.nio.file.attribute.FileTime.fromMillis(0));
            assertEquals("gzip", InProcess.get("/assets/app-1a2b.js").header("Accept-Encoding", "gzip, br").send(h).header("Content-Encoding"));
        }
    }

    @Test void aProxyThatRewritesHostDoesNotBreakForms() throws Exception {
        try (Container app = compile("@Controller public class Api { @Post(\"/f\") String f(Form form) { return \"ok\"; } }")
                .expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            for (String[] sent : new String[][] {{"same-origin", "200"}, {"none", "200"}, {"same-site", "403"}, {"cross-site", "403"}}) {
                assertEquals(Integer.parseInt(sent[1]), InProcess.post("/f").header("Content-Type", "application/x-www-form-urlencoded")
                        .header("Origin", "http://localhost:5173").header("Host", "localhost:8080").header("Sec-Fetch-Site", sent[0])
                        .body("a=1").send(h).status(), sent[0]);
            }
        }
    }

    // ------------------------------------------------------------------ static files

    @Test void staticFilesStayInsideTheirDirectory() throws Exception {
        Path site = Files.createDirectories(dir.resolve("site/sub")).getParent();
        Files.writeString(site.resolve("index.html"), "<p>home</p>");
        Files.writeString(site.resolve("sub/data.txt"), "0123456789");
        Files.writeString(site.resolve(".env"), "SECRET");
        Files.writeString(Files.createDirectories(site.resolve(".git")).resolve("config"), "SECRET");
        Files.writeString(dir.resolve("outside.txt"), "SECRET");
        try (Container app = compile(PLAIN).expectSuccess().app("t.MainWiring").property("web.static.dir", site.toString()).start()) {
            Handler h = app.get(Handler.class);
            var home = InProcess.get("/").send(h);
            assertEquals("<p>home</p>", home.text());
            assertEquals("text/html; charset=utf-8", home.header("Content-Type"));
            var data = InProcess.get("/sub/data.txt").send(h);
            assertEquals("0123456789", data.text());
            assertEquals(304, InProcess.get("/sub/data.txt").header("If-None-Match", data.header("ETag")).send(h).status());
            var part = InProcess.get("/sub/data.txt").header("Range", "bytes=2-4").send(h);
            assertEquals(206, part.status());
            assertEquals("234", part.text());
            assertEquals("bytes 2-4/10", part.header("Content-Range"));
            assertEquals("789", InProcess.get("/sub/data.txt").header("Range", "bytes=-3").send(h).text());
            assertEquals("89", InProcess.get("/sub/data.txt").header("Range", "bytes=8-99").send(h).text());
            assertEquals(416, InProcess.get("/sub/data.txt").header("Range", "bytes=10-").send(h).status());
            assertEquals("0123456789", InProcess.get("/sub/data.txt").header("Range", "bytes=0-1,3-4").send(h).text());
            for (String target : new String[] {"/.env", "/.git/config", "/%2eenv", "/..%2foutside.txt", "/sub%2f..%2f..%2foutside.txt",
                    "/..%5coutside.txt", "/../outside.txt", "/%2e%2e/outside.txt", "/sub//data.txt", "/sub", "/sub/data.txt%00.html",
                    "/sub/data.txt.", "/sub/data.txt::$DATA", "/NUL", "/con.txt", "/GIT~1/config", "/C:/Windows/win.ini"}) {
                var r = InProcess.get(target).send(h);
                assertTrue(r.status() == 404 || r.status() == 400, target + " gave " + r.status());
                assertFalse(r.text().contains("SECRET"), target);
            }
            // random paths made of the pieces traversal attacks are built from
            String[] pieces = {"/", "..", ".", "%2e", "%2f", "%5c", "%00", "outside.txt", ".env", "sub", "data.txt", "\\", ":", "%25", "~1", " "};
            Random random = new Random(2);
            for (int round = 0; round < 20_000; round++) {
                StringBuilder target = new StringBuilder("/");
                for (int i = random.nextInt(8); i >= 0; i--) target.append(pieces[random.nextInt(pieces.length)]);
                var r = InProcess.get(target.toString()).send(h);
                assertTrue(r.status() == 200 || r.status() == 404 || r.status() == 400, target + " gave " + r.status());
                assertFalse(r.text().contains("SECRET"), target.toString());
            }
        }
    }

    // ------------------------------------------------------------------ a second body format

    @Test void anotherCodecIsChosenByContentType() throws Exception {
        try (Container app = compile(
                "@Component public class Lines implements BodyCodec {"
                        + " public String mediaType() { return \"text/plain\"; }"
                        + " public byte[] write(Object v) { return String.valueOf(v).getBytes(); }"
                        + " public Object read(byte[] b, java.lang.reflect.Type t) { return new Note(new String(b)); } }",
                "public record Note(String text) { }",
                "@Controller public class Api { @Post(\"/n\") Note add(Note note) { return note; } }")
                .expectSuccess().app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("Note[text=hi]", InProcess.post("/n").header("Content-Type", "text/plain").header("Accept", "text/plain").body("hi").send(h).text());
            assertEquals("{\"text\":\"hi\"}", InProcess.post("/n").header("Content-Type", "text/plain").header("Accept", "*/*").body("hi").send(h).text());
            assertEquals(403, InProcess.post("/n").header("Content-Type", "text/plain").header("Origin", "https://evil.test").body("hi").send(h).status());
        }
    }

    /** What a form of another site can send, whichever format an application reads it with. */
    @Test void noCodecTakesAFormFromAnotherSite() throws Exception {
        for (String type : new String[] {"application/x-www-form-urlencoded", "multipart/form-data"}) {
            try (Container app = compile(
                    "@Component public class Lines implements BodyCodec {"
                            + " public String mediaType() { return \"" + type + "\"; }"
                            + " public byte[] write(Object v) { return String.valueOf(v).getBytes(); }"
                            + " public Object read(byte[] b, java.lang.reflect.Type t) { return new Note(new String(b)); } }",
                    "public record Note(String text) { }",
                    "@Controller public class Api { @Post(\"/n\") Note add(Note note) { return note; } }")
                    .expectSuccess().app("t.MainWiring").start()) {
                Handler h = app.get(Handler.class);
                assertEquals(200, InProcess.post("/n").header("Content-Type", type).body("hi").send(h).status());
                assertEquals(403, InProcess.post("/n").header("Content-Type", type).header("Origin", "https://evil.test").body("hi").send(h).status(), type);
            }
        }
    }
}
