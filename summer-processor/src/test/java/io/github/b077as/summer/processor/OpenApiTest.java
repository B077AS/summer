package io.github.b077as.summer.processor;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The API description an application serves: what is inferred, the three places text can be written, and their mistakes. */
class OpenApiTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.openapi.*; "
            + "import io.github.b077as.summer.http.Response; ";

    private static final String MAIN = IMPORTS + "/** Talks to fiscal printers. */ @Doc(\"Till service\") @App @Use(OpenApi.class) public class Main { }";

    private static final String RECEIPT = IMPORTS + "/** A receipt.\n * @param total what was paid, in cents\n */\n"
            + "public record Receipt(UUID id, @Range(min = 1) long total, List<Line> lines, Map<String, Integer> counts,"
            + " Optional<String> note, Kind kind, @Example(\"Ann\") @Length(max = 40) String cashier,"
            + " @io.github.b077as.json.annotation.JsonProperty(\"till_no\") int till,"
            + " @io.github.b077as.json.annotation.JsonIgnore String secret) {\n"
            + " public enum Kind { SALE, REFUND }\n"
            + " /** One line. */\n public record Line(@Pattern(\"[A-Z]+\") String code, Optional<Line> parent) { } }";

    private static final String MISSING = IMPORTS + "public class NoJournal extends NotFound { private static final long serialVersionUID = 1L; public NoJournal() { super(\"none\"); } }";

    private static final String CLOSED = IMPORTS + "public class Closed extends RuntimeException { private static final long serialVersionUID = 1L; }";

    private static final String PRINTER = IMPORTS + "public class PrinterDown extends RuntimeException { private static final long serialVersionUID = 1L; }";

    private static final String ERRORS = IMPORTS + "@Controller public class Errors {"
            + " @Catch Conflict closed(Closed e) { return new Conflict(\"closed\"); } }";

    private static final String JOURNALS = IMPORTS + "/** Journals of a till. */\n@Controller(\"/journals\") public class JournalController {\n"
            + " /** Opens a journal. The till must be closed.\n * @param id the till\n * @return the receipt\n"
            + " * @throws NoJournal the till has none\n * @throws PrinterDown 503 the printer does not answer\n */\n"
            + " @Post(\"/{id}\") public Receipt open(UUID id, Optional<Integer> copies, Receipt body) throws Closed { return body; }\n"
            + " @Get(\"/{id}\") public Optional<Receipt> read(UUID id, @Header(\"X-Till\") String till) { return Optional.empty(); }\n"
            + " @Delete(\"/{id}\") public void close(UUID id) { }\n"
            + " @Get(\"/{id}/slip\") public void slip(UUID id, Response response) { }\n"
            + " @Get(\"/hidden\") @Hidden public String internal() { return \"\"; } }";

    private static final String DOCS = IMPORTS + "@DocsFor(JournalController.class)\n@Failure(value = Closed.class, when = \"already closed\")\n"
            + "interface JournalDocs {\n"
            + " @Doc(value = \"Closes a journal\", description = \"Prints the totals first.\") void close(@Doc(\"the till\") UUID id);\n"
            + " /** The slip to hand over. */ @Doc(produces = \"application/pdf\") void slip();\n}";

    private Compile app() throws IOException {
        Compile compile = new Compile(dir.resolve("app"));
        compile.resource("api-docs/JournalController.read.md", "Reads **one** journal.\n\nMarkdown is kept.");
        compile.resource("api-docs/JournalController.read.200.json", "{\"id\":\"00000000-0000-0000-0000-000000000001\",\"total\":5,"
                + "\"lines\":[{\"code\":\"A\"}],\"counts\":{\"a\":1},\"kind\":\"SALE\",\"cashier\":\"Bo\",\"till_no\":3}");
        return compile.sources("t", MAIN, RECEIPT, MISSING, CLOSED, PRINTER, ERRORS, JOURNALS, DOCS).expectSuccess();
    }

    @SuppressWarnings("unchecked")
    private static <T> T at(Object tree, String... keys) {
        for (String key : keys) {
            if (!(tree instanceof Map<?, ?> map) || !map.containsKey(key)) {
                throw new AssertionError("no '" + key + "' of " + String.join(" > ", keys) + " in " + tree);
            }
            tree = map.get(key);
        }
        return (T) tree;
    }

    @Test void errorsAreShownAsTheApplicationWritesThem() throws Exception {
        Compile compile = new Compile(dir.resolve("own"));
        compile.sources("t", MAIN, CLOSED, MISSING,
                IMPORTS + "public record ApiError(String code) { }",
                IMPORTS + "public record Problem(String why) { }",
                IMPORTS + "@Controller public class Errors {"
                        + " @Catch Conflict closed(Closed e) { return new Conflict(\"closed\"); }"
                        + " @Catch ApiError known(HttpError e, Response response) { return new ApiError(\"a\"); }"
                        + " @Catch Problem crash(Exception e, Response response) { return new Problem(\"b\"); } }",
                IMPORTS + "@Controller public class Api {\n /** Reads.\n * @throws NoJournal the till has none\n */\n"
                        + " @Get(\"/{id}\") public Optional<String> read(UUID id) throws Closed { return Optional.empty(); } }").expectSuccess();
        try (Container app = compile.app("t.MainWiring").start()) {
            Object spec = Json77.builder().build().read(InProcess.get("/openapi.json").send(app.get(Handler.class)).text(), Object.class);
            Object read = at(spec, "paths", "/{id}", "get");
            for (String status : List.of("400", "404", "409")) {
                assertEquals("#/components/schemas/ApiError", at(read, "responses", status, "content", "application/json", "schema", "$ref"), status);
            }
            assertEquals("- Not found\n- `NoJournal`: the till has none", at(read, "responses", "404", "description"));
            // the application's own Problem does not take the place of Summer's
            assertEquals("#/components/schemas/Problem_2", at(read, "responses", "500", "content", "application/json", "schema", "$ref"));
        }
    }

    /** Its licence asks for the text and the notice; so do those of the code inside the script. */
    @Test void swaggerUiComesWithItsLicences() throws Exception {
        for (String file : List.of("/META-INF/licenses/swagger-ui/LICENSE", "/META-INF/licenses/swagger-ui/NOTICE",
                "/io/github/b077as/summer/openapi/ui/swagger-ui-bundle.js.LICENSE.txt")) {
            try (var in = io.github.b077as.summer.openapi.OpenApi.class.getResourceAsStream(file)) {
                assertTrue(in != null && in.readAllBytes().length > 50, file);
            }
        }
    }

    @Test void theApplicationServesWhatItsCodeSays() throws Exception {
        Compile compile = app();
        try (Container app = compile.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var response = InProcess.get("/openapi.json").send(h);
            assertEquals(200, response.status(), response.text());
            Object spec = Json77.builder().build().read(response.text(), Object.class);
            assertEquals("3.1.0", at(spec, "openapi"));
            assertEquals("Till service", at(spec, "info", "title"));
            assertEquals("Talks to fiscal printers.", at(spec, "info", "description"));
            assertEquals(Set.of("/journals/{id}", "/journals/{id}/slip"), ((Map<?, ?>) at(spec, "paths")).keySet(),
                    "not the hidden route, nor the documentation's own");

            Object open = at(spec, "paths", "/journals/{id}", "post");
            assertEquals("Opens a journal", at(open, "summary"));
            assertEquals("The till must be closed.", at(open, "description"));
            List<Map<String, Object>> parameters = at(open, "parameters");
            assertEquals(List.of("id", "copies"), parameters.stream().map(p -> p.get("name")).toList());
            assertEquals("the till", parameters.get(0).get("description"));
            assertEquals(Boolean.FALSE, parameters.get(1).get("required"));
            assertEquals("#/components/schemas/Receipt", at(open, "requestBody", "content", "application/json", "schema", "$ref"));
            assertEquals("the receipt", at(open, "responses", "200", "description"));
            assertEquals(Set.of("200", "400", "404", "409", "500", "503"), ((Map<?, ?>) at(open, "responses")).keySet());
            assertEquals("`NoJournal`: the till has none", at(open, "responses", "404", "description"));
            assertEquals("`Closed`: already closed", at(open, "responses", "409", "description"));
            assertEquals("`PrinterDown`: the printer does not answer", at(open, "responses", "503", "description"));

            Object read = at(spec, "paths", "/journals/{id}", "get");
            assertEquals("Reads **one** journal.\n\nMarkdown is kept.", at(read, "description"));
            assertEquals("Bo", at(read, "responses", "200", "content", "application/json", "example", "cashier"));
            assertTrue(((Map<?, ?>) at(read, "responses")).containsKey("404"), "an Optional answer");
            List<Map<String, Object>> headers = at(read, "parameters");
            assertEquals("header", headers.get(1).get("in"));
            assertEquals("X-Till", headers.get(1).get("name"));

            Object close = at(spec, "paths", "/journals/{id}", "delete");
            assertEquals("Closes a journal", at(close, "summary"));
            assertEquals("Prints the totals first.", at(close, "description"));
            assertEquals("No content", at(close, "responses", "204", "description"));
            Object slip = at(spec, "paths", "/journals/{id}/slip", "get");
            assertEquals("The slip to hand over", at(slip, "summary"));
            at(slip, "responses", "200", "content", "application/pdf");

            Object receipt = at(spec, "components", "schemas", "Receipt");
            assertEquals("A receipt.", at(receipt, "description"));
            assertEquals("what was paid, in cents", at(receipt, "properties", "total", "description"));
            assertEquals(1, ((Number) at(receipt, "properties", "total", "minimum")).intValue());
            assertEquals("uuid", at(receipt, "properties", "id", "format"));
            assertEquals("integer", at(receipt, "properties", "counts", "additionalProperties", "type"));
            assertEquals("Ann", at(receipt, "properties", "cashier", "example"));
            assertEquals(40, ((Number) at(receipt, "properties", "cashier", "maxLength")).intValue());
            assertTrue(((Map<?, ?>) at(receipt, "properties")).containsKey("till_no"));
            assertFalse(((Map<?, ?>) at(receipt, "properties")).containsKey("secret"));
            assertFalse(((List<?>) at(receipt, "required")).contains("note"));
            assertEquals("#/components/schemas/Line", at(receipt, "properties", "lines", "items", "$ref"));
            Object line = at(spec, "components", "schemas", "Line");
            assertEquals("One line.", at(line, "description"));
            assertEquals("[A-Z]+", at(line, "properties", "code", "pattern"));
            assertEquals(List.of("SALE", "REFUND"), at(spec, "components", "schemas", "Kind", "enum"));

            var page = InProcess.get("/docs").send(h);
            assertTrue(page.text().contains("swagger-ui-bundle.js") && !page.text().contains("http"), page.text());
            for (String file : List.of("swagger-ui-bundle.js", "swagger-ui.css", "init.js")) {
                assertEquals(200, InProcess.get("/docs/" + file).send(h).status(), file);
            }
            assertEquals(404, InProcess.get("/docs/other.js").send(h).status());
        }
        String sources = Files.readString(compile.out.resolve("META-INF/summer/openapi/t.MainWiring.sources.txt"), StandardCharsets.UTF_8);
        assertTrue(sources.contains("description: api-docs/JournalController.read.md") && sources.contains("summary: the annotations of JournalDocs"), sources);
    }

    @Test void itCanBeRenamedOrSwitchedOffByProperty() throws Exception {
        Compile compile = app();
        try (Container app = compile.app("t.MainWiring").property("openapi.title", "Tills").property("openapi.version", "7").start()) {
            Object spec = Json77.builder().build().read(InProcess.get("/openapi.json").send(app.get(Handler.class)).text(), Object.class);
            assertEquals("Tills", at(spec, "info", "title"));
            assertEquals("7", at(spec, "info", "version"));
        }
        try (Container app = compile.app("t.MainWiring").property("openapi.enabled", "false").start()) {
            assertEquals(404, InProcess.get("/openapi.json").send(app.get(Handler.class)).status());
            assertEquals(404, InProcess.get("/docs").send(app.get(Handler.class)).status());
        }
    }

    @Test void withSecurityItIsClosedToStrangersAndSaysWhatRoutesWant() throws Exception {
        Compile compile = new Compile(dir.resolve("secured")).sources("t",
                IMPORTS + "import io.github.b077as.summer.security.*; @App @Use({OpenApi.class, Security.class}) public class Main { }",
                IMPORTS + "import io.github.b077as.summer.security.*; @Component public class Users implements UserStore {"
                        + " public Optional<User> byLogin(String n) { return Optional.empty(); }"
                        + " public Optional<User> byId(String id) { return Optional.empty(); } }",
                IMPORTS + "import io.github.b077as.summer.security.*; @Controller public class Things {"
                        + " @Public @Get(\"/open\") public String open() { return \"\"; }"
                        + " @Allow @Get(\"/mine\") public String mine() { return \"\"; }"
                        + " @Allow(\"admin\") @Get(\"/admin\") public String admin() { return \"\"; } }").expectSuccess();
        try (Container app = compile.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals(401, InProcess.get("/openapi.json").send(h).status());
            assertEquals(401, InProcess.get("/docs").send(h).status());
        }
        Compile opened = new Compile(dir.resolve("opened")).sources("t",
                IMPORTS + "import io.github.b077as.summer.security.*; @App @Use({OpenApi.class, Security.class}) public class Main { }",
                IMPORTS + "import io.github.b077as.summer.security.*; @Component public class Users implements UserStore {"
                        + " public Optional<User> byLogin(String n) { return Optional.empty(); }"
                        + " public Optional<User> byId(String id) { return Optional.empty(); } }",
                IMPORTS + "import io.github.b077as.summer.security.*; @Component public class Paths implements SecurityRules {"
                        + " public void rules(Rules r) { r.open(\"/docs\", \"/docs/**\", \"/openapi.json\"); } }").expectSuccess();
        try (Container app = opened.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            for (String path : List.of("/openapi.json", "/docs", "/docs/init.js")) assertEquals(200, InProcess.get(path).send(h).status(), path);
        }
        String spec = Files.readString(compile.out.resolve("META-INF/summer/openapi/t.MainWiring.json"), StandardCharsets.UTF_8);
        Object tree = Json77.builder().build().read(spec, Object.class);
        assertFalse(((Map<?, ?>) at(tree, "paths", "/open", "get", "responses")).containsKey("401"));
        assertTrue(((Map<?, ?>) at(tree, "paths", "/mine", "get", "responses")).containsKey("401"));
        assertFalse(((Map<?, ?>) at(tree, "paths", "/mine", "get", "responses")).containsKey("403"));
        assertTrue(((Map<?, ?>) at(tree, "paths", "/admin", "get", "responses")).containsKey("403"));
    }

    /** Another module's classes are only class files: their comments are the ones it saved. */
    @Test void commentsOfALibraryReachTheApplication() throws Exception {
        Compile library = new Compile(dir.resolve("lib")).sources("lib",
                "/** A thing kept.\n * @param name what it is called\n */\npublic record Thing(String name) { }",
                IMPORTS + "@Controller public class Shelf { /** Takes a thing down. */ @Get(\"/thing\") public Thing thing() { return null; } }");
        library.expectSuccess();
        Compile app = new Compile(dir.resolve("uses")).library(library)
                .sources("t", IMPORTS + "@App @Use({OpenApi.class, lib.Shelf.class}) public class Main { }").expectSuccess();
        Object tree = Json77.builder().build().read(Files.readString(app.out.resolve("META-INF/summer/openapi/t.MainWiring.json"),
                StandardCharsets.UTF_8), Object.class);
        assertEquals("Takes a thing down", at(tree, "paths", "/thing", "get", "summary"));
        assertEquals("what it is called", at(tree, "components", "schemas", "Thing", "properties", "name", "description"));
    }

    /** OpenAPI forbids {@code /x/{id}} beside {@code /x/{name}}: one path, and the later routes take the first names. */
    @Test void onePathIsSpeltOnce() throws Exception {
        Compile compile = new Compile(dir.resolve("spelt")).sources("t", MAIN, IMPORTS + "@Controller(\"/x\") public class Things {"
                + " @Get(\"/{id}/{part}\") public String read(long id, String part) { return \"\"; }"
                + " @Delete(\"/{name}/{piece}\") public void drop(String name, String piece) { } }").expectSuccess();
        Object tree = Json77.builder().build().read(Files.readString(compile.out.resolve("META-INF/summer/openapi/t.MainWiring.json"),
                StandardCharsets.UTF_8), Object.class);
        Map<?, ?> paths = at(tree, "paths");
        assertEquals(1, paths.size(), paths.toString());
        Object path = paths.values().iterator().next();
        List<String> names = List.of(((String) paths.keySet().iterator().next()).split("/"));
        for (String verb : List.of("get", "delete")) {
            List<Map<String, Object>> parameters = at(path, verb, "parameters");
            for (Map<String, Object> parameter : parameters) {
                assertTrue(names.contains("{" + parameter.get("name") + "}"), verb + " " + parameter + " in " + paths.keySet());
            }
        }
    }

    @Test void aRecordJavaRejectsIsJavacsToReport() throws IOException {
        Compile compile = new Compile(dir.resolve("illegal")).sources("t", MAIN, "public record Item(String wait) { }",
                IMPORTS + "@Controller public class Items { @Get(\"/item\") public Item item() { return null; } }");
        assertFalse(compile.ok);
        assertTrue(compile.errors().contains("wait"), compile.errors());
    }

    /** A page says where it is, not only what is on it: in the answer and in the description alike. */
    @Test void aPageIsAnObject() throws Exception {
        Compile compile = new Compile(dir.resolve("page")).sources("t", MAIN, "public record Item(String name) { }",
                IMPORTS + "import io.github.b077as.summer.core.Page; @Controller public class Items { @Get(\"/items\")"
                        + " public Page<Item> items() { return new Page<>(List.of(new Item(\"a\")), 2, 1, 3); } }").expectSuccess();
        try (Container app = compile.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("{\"items\":[{\"name\":\"a\"}],\"number\":2,\"size\":1,\"total\":3}", InProcess.get("/items").send(h).text());
            Object spec = Json77.builder().build().read(InProcess.get("/openapi.json").send(h).text(), Object.class);
            assertEquals(Set.of("items", "number", "size", "total"), ((Map<?, ?>) at(spec, "components", "schemas", "PageOfItem", "properties")).keySet());
        }
    }

    @Test void theGlobalJsonNamingIsFollowed() throws Exception {
        Compile compile = new Compile(dir.resolve("snake"));
        compile.resource("application.properties", "json77.naming=snake_case\n");
        compile.sources("t", MAIN, "public record Item(String firstName) { }",
                IMPORTS + "@Controller public class Items { @Get(\"/item\") public Item item() { return null; } }").expectSuccess();
        Object tree = Json77.builder().build().read(Files.readString(compile.out.resolve("META-INF/summer/openapi/t.MainWiring.json"),
                StandardCharsets.UTF_8), Object.class);
        assertTrue(((Map<?, ?>) at(tree, "components", "schemas", "Item", "properties")).containsKey("first_name"));
    }

    private void fails(String message, String controller, String docs, String... files) throws IOException {
        Compile compile = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        for (int i = 0; i < files.length; i += 2) compile.resource("api-docs/" + files[i], files[i + 1]);
        List<String> all = new ArrayList<>(List.of(MAIN, IMPORTS + "@Controller public class Things { " + controller + " }"));
        if (docs != null) all.add(IMPORTS + "@DocsFor(Things.class) interface ThingDocs { " + docs + " }");
        compile.sources("t", all.toArray(String[]::new));
        assertFalse(compile.ok, "expected a failed build: " + message);
        assertTrue(compile.errors().contains(message), () -> "expected '" + message + "' in:\n" + compile.errors());
    }

    private static final String GET = "@Get(\"/a\") public String a() { return \"\"; }";

    /** The Javadoc of a route may hold a long listing. */
    @Test void aLongListingInACommentIsRead() {
        String code = "a line of code;\n".repeat(2000);
        assertTrue(Javadoc.parse("Reads. {@code " + code + "}").description().contains("a line of code;"));
        assertTrue(Javadoc.parse("Reads. {@code " + code).description().contains("a line of code;"));
        assertEquals("`a{b}c`", Javadoc.parse("{@code a{b}c}").summary());
    }

    @Test void anAnnotatedStringIsStillText() throws Exception {
        Compile c = new Compile(dir.resolve("text")).sources("t", MAIN, IMPORTS
                + "@Controller public class Api { @Get(\"/x\") @io.github.b077as.summer.data.Nullable String x() { return null; } }").expectSuccess();
        Object description = Json77.builder().build().read(Files.readString(c.out.resolve("META-INF/summer/openapi/t.MainWiring.json")), Object.class);
        assertTrue(OpenApiTest.<Map<?, ?>>at(description, "paths", "/x", "get", "responses", "200", "content").containsKey("text/plain"));
    }

    @Test void mistakesDoNotBuild() throws IOException {
        fails("is written twice: in Javadoc and in the annotations of ThingDocs", "/** One. */ " + GET, "@Doc(\"Two\") void a();");
        fails("is written twice", "/** One. More. */ " + GET, null, "Things.a.md", "Other");
        fails("no route of Things is", GET, "void b();");
        fails("there is no route Things.b", GET, null, "Things.b.md", "text");
        fails("the name is not", GET, null, "notes.txt", "text");
        fails("there is no one controller named Thing", GET, null, "Thing.md", "text");
        fails("the route has no answer 409", GET, null, "Things.a.409.json", "{}");
        fails("$ should be a string", "@Get(\"/a\") public Optional<String> a() { return null; }", null, "Things.a.200.json", "{}");
        fails("not JSON", "@Get(\"/a\") public List<Integer> a() { return null; }", null, "Things.a.200.json", "{");
        fails("$[1] should be a whole number", "@Get(\"/a\") public List<Integer> a() { return null; }", null, "Things.a.200.json", "[1,\"x\"]");
        fails("no exception of that name", "/** @throws Nothing never */ " + GET, null);
        fails("what status does RuntimeException answer with", "/** @throws RuntimeException at times */ " + GET, null);
        fails("there is no such parameter", "/** @param x nothing */ " + GET, null);
        fails("do not write the status 418", "/** @throws NotFound 418 teapot */ " + GET, null);
    }
}
