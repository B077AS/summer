package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** summer-pages: what a template turns into, what it escapes, and what fails the build. */
class PagesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.pages.*; "
            + "import io.github.b077as.summer.pages.Page; ";

    private static final String HOSTILE = "</script><script>alert(1)</script>\"'&{x}";

    /** Compiles an application with these templates (name, content, ...) and these types. */
    private Compile compile(Map<String, String> templates, String... types) throws IOException {
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        for (var t : templates.entrySet()) c.resource("templates/" + t.getKey() + ".html", t.getValue());
        List<String> all = new ArrayList<>(List.of("@App @Use(io.github.b077as.summer.pages.Pages.class) public class Main { }"));
        for (String type : types) all.add(IMPORTS + type);
        return c.sources("t", all.toArray(String[]::new));
    }

    private static String html(Compile c, String view, Object... arguments) throws Exception {
        var constructor = c.type("t." + view).getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var render = c.type("t." + view + "_View").getMethod("html", c.type("t." + view));
        return (String) render.invoke(null, constructor.newInstance(arguments));
    }

    /** One view of {@code record Demo(<fields>)} with this template. */
    private String demo(String fields, String template, Object... arguments) throws Exception {
        Compile c = compile(Map.of("demo", template), "public enum Color { RED, GREEN }",
                "public record Person(String name, Optional<String> nick, Person boss) { }",
                "@View(\"demo\") public record Demo(" + fields + ") { }").expectSuccess();
        return html(c, "Demo", arguments).strip();
    }

    private void rejected(String fields, String template, String message) throws Exception {
        Compile c = compile(Map.of("demo", template), "public enum Color { RED, GREEN }",
                "public record Box(String name, int size, @io.github.b077as.json.annotation.JsonIgnore String hidden) { }",
                "@View(\"demo\") public record Demo(" + fields + ") { }");
        assertFalse(c.ok, "accepted: " + template);
        assertTrue(c.errors().contains(message), () -> "expected <" + message + "> in\n" + c.errors());
    }

    @Test void valuesAreEscapedAndMissingOnesShowNothing() throws Exception {
        assertEquals("<p title=\"a&quot;b&lt;\">&lt;i&gt; &amp; &#39;|||none</p>",
                demo("String text, String quote, Person person",
                        "<p title=\"{quote}\">{text}|{person.name}|{person.boss.boss.name}|{person.nick or 'none'}</p>",
                        "<i> & '", "a\"b<", null));
    }

    @Test void conditionsAndLoops() throws Exception {
        String template = "<p sm-if=\"n > 5 and not flag\">big</p> <p sm-else sm-if=\"n == 2\">two</p> <p sm-else>other</p>"
                + "<ul><li sm-each=\"x, i : items\" sm-class.first=\"i == 0\" class=\"row\">{i + 1}:{x | upper}</li><li sm-empty>none</li></ul>";
        assertEquals("<p>two</p><ul><li class=\"row first\">1:A</li><li class=\"row\">2:B</li></ul>",
                demo("int n, boolean flag, List<String> items", template, 2, false, List.of("a", "b")));
        assertEquals("<p>big</p><ul><li>none</li></ul>", demo("int n, boolean flag, List<String> items", template, 9, false, null));
        assertEquals("<p>other</p><ul><li>none</li></ul>", demo("int n, boolean flag, List<String> items", template, 9, true, List.of()));
    }

    @Test void attributesAppearOnlyWhenTheyMeanSomething() throws Exception {
        assertEquals("<button disabled data-on=\"false\">x</button><div hidden></div>",
                demo("boolean locked, boolean open, String note",
                        "<button disabled=\"{locked}\" title=\"{note}\" data-on=\"{open}\">x</button><div sm-show=\"open\"></div>",
                        true, false, null));
    }

    @Test void urlsCannotRunCodeOrLeaveTheirPlace() throws Exception {
        String template = "<a href=\"{link}\">a</a><a href=\"/o/{id}?q={link}\">b</a>";
        assertEquals("<a href=\"about:invalid\">a</a><a href=\"/o/..%2Fx?q=%20JavaScript%3Aalert%281%29\">b</a>",
                demo("String link, String id", template, " JavaScript:alert(1)", "../x"));
        assertEquals("<a href=\"about:invalid\">a</a><a href=\"/o/%252E%252E?q=java%09script%3Ax\">b</a>",
                demo("String link, String id", template, "java\tscript:x", ".."));
        assertTrue(demo("String link, String id", template, "/fine?a=1&b=2", "7").startsWith("<a href=\"/fine?a=1&amp;b=2\">a</a>"));
    }

    @Test void matchCoversEveryConstant() throws Exception {
        Compile c = compile(Map.of("demo", "<td sm-match=\"color\"><b sm-case=\"RED\">r</b> <b sm-case=\"GREEN\">g</b></td>{color == RED}"),
                "public enum Color { RED, GREEN }", "@View(\"demo\") public record Demo(Color color) { }").expectSuccess();
        Object green = c.type("t.Color").getEnumConstants()[1];
        assertEquals("<td><b>g</b></td>false", html(c, "Demo", green));
        rejected("Color color", "<td sm-match=\"color\"><b sm-case=\"RED\">r</b></td>", "sm-match misses GREEN");
    }

    @Test void scriptsGetOnlyWhatTheSampleNames() throws Exception {
        String template = """
                <script>
                  const url = 'http://x'; // a comment
                  const s = "// @page";
                  const t = `
                  // @page
                  ${url}`;
                  // @page
                  const rows = [
                    { id: 1, name: "sample" },
                  ];
                  // @page first.name
                  const who = "x";
                  // @page
                  let missing = 0;
                </script>""";
        Compile c = compile(Map.of("demo", template), "public record Row(int id, String name, String secret) { }",
                "@View(\"demo\") public record Demo(List<Row> rows, Row first, Integer missing) { }").expectSuccess();
        var row = c.type("t.Row").getDeclaredConstructors()[0];
        Object one = row.newInstance(7, HOSTILE, "SECRET");
        String out = html(c, "Demo", List.of(one), one, null);
        assertFalse(out.contains("SECRET"), out);
        assertEquals(1, out.split("</script>", -1).length - 1, out);
        assertTrue(out.contains("const rows = [{\"id\":7,\"name\":\"\\u003c/script\\u003e\\u003cscript\\u003ealert(1)"), out);
        assertTrue(out.contains("const who = \"\\u003c/script"), out);
        assertTrue(out.contains("let missing = null;"), out);
        assertTrue(out.contains("const s = \"// @page\";") && out.contains("  // @page\n  ${url}`;"), out);
    }

    @Test void anEmptySampleSendsTheWholeRecordButNothingHidden() throws Exception {
        Compile c = compile(Map.of("demo", "<script>\n// @page\nconst all = [];\n</script>"),
                "public interface Account { @io.github.b077as.json.annotation.JsonIgnore String token(); }",
                "public record Row(String name, String passwordHash, String token) implements Account { }",
                "@View(\"demo\") public record Demo(List<Row> all) { }").expectSuccess();
        Object row = c.type("t.Row").getDeclaredConstructors()[0].newInstance("ann", "HASH", "TOKEN");
        assertEquals("<script>\n// @page\nconst all = [{\"name\":\"ann\"}];\n</script>", html(c, "Demo", List.of(row)));
    }

    @Test void componentsSlotsAndThemes() throws Exception {
        Map<String, String> templates = Map.of(
                "demo", "<sm-layout title=\"Hi {name}\"><b sm-slot=\"side\">{name}</b><p>{name}</p></sm-layout>"
                        + "<sm-badge color=\"red\"/><sm-badge>{name}</sm-badge>",
                "components/layout", "<params title side=\"x\"/><h1>{title}</h1><aside><slot name=\"side\"/></aside><main><slot/></main>",
                "components/badge", "<params color=\"gray\"/><i class=\"{color}\"><slot>new</slot></i>",
                "dark/badge", "<params color=\"black\"/><em class=\"{color}\"><slot/></em>");
        Compile light = compile(templates, "@View(\"demo\") public record Demo(String name) { }").expectSuccess();
        assertEquals("<h1>Hi a</h1><aside><b>a</b></aside><main><p>a</p></main><i class=\"red\">new</i><i class=\"gray\">a</i>",
                html(light, "Demo", "a"));
        Compile dark = compile(templates, "@View(value = \"demo\", components = \"dark\") public record Demo(String name) { }").expectSuccess();
        assertTrue(html(dark, "Demo", "a").endsWith("<em class=\"red\"></em><em class=\"black\">a</em>"));
    }

    @Test void drawingsMayCloseThemselves() throws Exception {
        assertEquals("<svg><g><path d=\"M0\"></path></g></svg>", demo("String d", "<svg><g><path d=\"{d}\"/></g></svg>", "M0"));
    }

    @Test void mistakesFailTheBuildWithTheirLine() throws Exception {
        rejected("String name", "\n<p>{nmae}</p>", "templates/demo.html:2: {nmae}: unknown name nmae");
        rejected("Box box", "{box.nmae}", "Box has no nmae; it has: name, size, hidden");
        rejected("Box box", "{box}", "cannot print a Box");
        rejected("String name", "<p>", "<p> is never closed");
        rejected("String name", "<div><p></div>", "</div> where </p>");
        rejected("String name", "<button onclick=\"go('{name}')\">x</button>", "could run as code");
        rejected("String name", "<p style=\"color:{name}\">x</p>", "could run as code");
        rejected("String name", "<p sm-iff=\"name\">x</p>", "unknown attribute sm-iff");
        rejected("String name", "<p sm-else>x</p>", "sm-else follows");
        rejected("String name", "<p>{name?.length}</p>", "a dot is already null-safe");
        rejected("String name", "<sm-nothing/>", "no template templates/components/nothing.html");
        rejected("String name", "<script>\n// @pgae\nconst a = 1;\n</script>", "did you mean // @page?");
        rejected("String name", "<script>\n// @page\nconst nmae = '';\n</script>", "the page has no nmae");
        rejected("String name", "<script>\n// @page\nconst name = 5;\n</script>", "is text, and the sample is not");
        rejected("String name", "<script>\n// @page\nconst name = '' + 'x';\n</script>", "nothing computed");
        rejected("Box box", "<script>\n// @page\nconst box = {hidden: ''};\n</script>", "is never sent");
        rejected("Object thing", "<script>\n// @page\nconst thing = {};\n</script>", "make a record");
        rejected("String name", "{can('x')}", "needs summer-security");
        rejected("String name", "<a data-hx-on:click=\"{name}\">x</a>", "could run as code");
        rejected("String name", "<script src=\"{name}\"></script>", "starts with a fixed path");
        rejected("String name", "<block sm-show=\"name\">x</block>", "needs a real element");
        rejected("String name", "<div/>", "is not closed in HTML");
    }

    private static final String[] APP = {
            "public record Row(long id, String title) { }",
            "@View(\"list\") public record Listing(Page<Row> rows) { }",
            "@Controller public class Pages {"
                    + " @Get(\"/list\") Listing list(Optional<Integer> page) {"
                    + "   List<Row> all = new ArrayList<>(); for (int i = 1; i <= 25; i++) all.add(new Row(i, \"row\" + i));"
                    + "   return new Listing(Page.of(all, page.orElse(1), 10)); }"
                    + " @Post(\"/go\") void go() { throw new Redirect(\"/list\"); } }"};

    private static final String LIST = "<html><body><h1>T</h1><div id=\"rows\" sm-fragment><p sm-each=\"r : rows\">{r.title}</p>"
            + "<sm-pager of=\"{rows}\" target=\"rows\"/></div></body></html>";

    @Test void controllersReturnPagesAndHtmxGetsAFragment() throws Exception {
        Compile c = compile(Map.of("list", LIST), APP).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var whole = InProcess.get("/list?q=a&page=2").send(h);
            assertEquals("text/html; charset=utf-8", whole.header("Content-Type"));
            assertTrue(whole.text().startsWith("<html><body><h1>T</h1><div id=\"rows\"><p>row11</p>"), whole.text());
            assertTrue(whole.text().contains("<a href=\"/list?q=a&amp;page=3\" hx-get=\"/list?q=a&amp;page=3\" hx-target=\"#rows\""), whole.text());
            var part = InProcess.get("/list").header("HX-Request", "true").header("HX-Target", "rows").send(h).text();
            assertTrue(part.startsWith("<div id=\"rows\"><p>row1</p>") && part.endsWith("</nav></div>"), part);
            var unknown = InProcess.get("/list").header("HX-Request", "true").header("HX-Target", "nope").send(h).text();
            assertTrue(unknown.startsWith("<html>"), unknown);
            assertTrue(InProcess.get("/summer/htmx.js").send(h).text().contains("htmx"));
            assertEquals("text/javascript; charset=utf-8", InProcess.get("/summer/pages.js").send(h).header("Content-Type"));

            var browser = InProcess.post("/go").send(h);
            assertEquals(303, browser.status());
            assertEquals("/list", browser.header("Location"));
            var script = InProcess.post("/go").header("HX-Request", "true").send(h);
            assertEquals(204, script.status());
            assertEquals("/list", script.header("HX-Redirect"));
        }
    }

    @Test void securityDecidesWhatIsShown() throws Exception {
        Compile c = compile(Map.of("demo", "<a sm-if=\"can('edit')\">e</a><a sm-if=\"is('ADMIN')\">a</a><a sm-if=\"not user\">in</a>"),
                "import io.github.b077as.summer.security.*; @View(\"demo\") public record Demo() { }").expectSuccess();
        assertEquals("<a>in</a>", html(c, "Demo"));
        var as = io.github.b077as.summer.security.Auth.class.getMethod("as", io.github.b077as.summer.security.User.class,
                io.github.b077as.summer.core.Task.class);
        String[] seen = new String[1];
        as.invoke(null, io.github.b077as.summer.security.User.of("1", "ADMIN"),
                (io.github.b077as.summer.core.Task) () -> seen[0] = html(c, "Demo"));
        assertEquals("<a>a</a>", seen[0]);
    }
}
