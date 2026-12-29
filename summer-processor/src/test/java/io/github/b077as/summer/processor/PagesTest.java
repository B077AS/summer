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
            + "import io.github.b077as.summer.core.Page; ";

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

    @Test void anElementWithoutAClassHasNoClassAttribute() throws Exception {
        String template = "<a sm-each=\"i : items\" sm-class.on=\"i == 1\">a</a><b sm-each=\"i : items\" sm-class.x=\"i > 0\" sm-class.y=\"i == 1 or i == 3\">b</b>"
                + "<i class=\"\" sm-class.z=\"items\">i</i>";
        assertEquals("<a>a</a><a class=\"on\">a</a><a>a</a><b>b</b><b class=\"x y\">b</b><b class=\"x\">b</b><i class=\"z\">i</i>",
                demo("List<Integer> items", template, List.of(0, 1, 2)));
        assertEquals("<i>i</i>", demo("List<Integer> items", template, List.of()));
    }

    @Test void aLoopInsideALoopReadsTheListOfItsItem() throws Exception {
        Compile c = compile(Map.of("demo", """
                <p sm-each="c : cards"><b sm-each="t : c.tags">{t | upper}</b><i sm-each="t : c.more">{t}</i><a sm-each="t : c.array">{t}</a><s sm-each="o : c.links">{o.url}</s></p><script>
                // @page
                const cards = [{ tags: ["x"], links: [{ url: "u" }] }];
                </script>"""),
                "public record Link(String url) { }",
                "public record Card(List<String> tags, java.util.Optional<List<String>> more, String[] array, List<Link> links) { }",
                "@View(\"demo\") public record Demo(List<Card> cards) { }").expectSuccess();
        Object link = c.type("t.Link").getConstructors()[0].newInstance("/a");
        Object card = c.type("t.Card").getConstructors()[0].newInstance(List.of("j", "k"), java.util.Optional.of(List.of("m")), new String[] {"n"}, List.of(link));
        String html = html(c, "Demo", List.of(card));
        assertTrue(html.startsWith("<p><b>J</b><b>K</b><i>m</i><a>n</a><s>/a</s></p>"), html);
        assertTrue(html.contains("[{\"tags\":[\"j\",\"k\"],\"links\":[{\"url\":\"/a\"}]}]"), html);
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

    @Test void aPageWhoseScriptsNothingServesDoesNotCompile() throws Exception {
        String view = "import io.github.b077as.summer.pages.View; @View(\"demo\") public record Demo(String name) { }";
        for (String[] step : new String[][] {{"<script src=\"/summer/pages.js\"></script>", "nothing would serve /summer/pages.js, which templates/demo.html loads: add @Use(Pages.class)"}, {"<p>{name}</p>", null}}) {
            Compile c = new Compile(dir.resolve("s" + System.nanoTime()));
            c.resource("templates/demo.html", step[0]);
            c.sources("t", "@App public class Main { }", view);
            assertEquals(step[1] == null, c.ok, c.errors());
            if (step[1] != null) assertTrue(c.errors().contains(step[1]), c.errors());
        }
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
        rejected("String name", "<div hx-disable>{name}</div>", "use hx-ignore");
        rejected("String name", "<div data-hx-disable=\"\">{name}</div>", "use hx-ignore");
        rejected("String name", "<a data-hx-on:click=\"{name}\">x</a>", "could run as code");
        rejected("String name", "<script src=\"{name}\"></script>", "starts with a fixed path");
        rejected("String name", "<block sm-show=\"name\">x</block>", "needs a real element");
        rejected("String name", "<div/>", "is not closed in HTML");
        rejected("String name", "<div hx-get=\"/x\" hx-trigger=\"every {name}\"></div>", "could run as code");
        rejected("String name", "<div hx-get=\"/x\" DATA-HX-TRIGGER=\"{name}\"></div>", "could run as code");
        for (String attribute : List.of("hx-vals:inherited", "hx-trigger:append", "data-hx-headers:inherited:append", "hx-config", "hx-status:4xx", "hx-boost",
                "hx-on", "hx-on::after:swap")) {
            rejected("String name", "<div " + attribute + "=\"{name}\"></div>", "could run as code");
        }
        rejected("String name", "<a hx-confirm=\"js:ask('{name}')\">x</a>", "could run as code");
        rejected("String name", "<a data-hx-confirm:inherited=\"js&colon;{name}\">x</a>", "could run as code");
        rejected("String name", "<a hx-confirm=\"j{name}\">x</a>", "could run as code");
        rejected("String name", "<meta HTTP-EQUIV=\"refresh\" content=\"0;url={name}\">", "could run as code");
        rejected("String name", "<meta http-equiv=\"{name}\" content=\"0;url=/x\">", "could run as code");
        rejected("String name", "<svg><script href=\"{name}\"></script></svg>", "starts with a fixed path");
        rejected("String name", "<svg><script xlink:href=\"{name}\"></script></svg>", "starts with a fixed path");
        rejected("String name", "<base href=\"{name}\">", "starts with a fixed path");
        rejected("Box box", "{box + ''}", "cannot print a Box");
        rejected("Box box", "{'x' + box}", "cannot print a Box");
        rejected("Box box", "{box | upper}", "cannot print a Box");
        rejected("Class<?> type", "{type}", "cannot print a Class");
    }

    /** Two directives on one element of which only one was carried out: the other's condition was forgotten without a word. */
    @Test void noConditionIsSilentlyLeftOut() throws Exception {
        rejected("Color c, boolean ok", "<div sm-match=\"c\"><b sm-case=\"RED\" sm-if=\"ok\">secret</b><b sm-else>x</b></div>", "sm-case and sm-if on one element");
        rejected("Color c, boolean ok", "<div sm-match=\"c\"><b sm-case=\"RED\">x</b><b sm-else sm-if=\"ok\">secret</b></div>", "sm-else and sm-if on one element");
        rejected("Color c, List<String> l", "<div sm-match=\"c\"><b sm-case=\"RED\" sm-each=\"x : l\">secret</b><b sm-else>x</b></div>", "sm-case and sm-each");
        rejected("List<String> l, boolean ok", "<p sm-each=\"x : l\">{x}</p><p sm-empty sm-if=\"ok\">secret</p>", "sm-empty and sm-if on one element");
        rejected("List<String> l, boolean ok", "<p sm-if=\"ok\">a</p><p sm-else sm-each=\"x : l\">secret</p>", "sm-else and sm-each on one element");
        rejected("boolean ok", "<p SM-IF=\"ok\">secret</p>", "unknown attribute SM-IF");
        assertEquals("<div></div>", demo("Color c, boolean ok", "<div sm-match=\"c\"><block sm-else><b sm-if=\"ok\">secret</b></block></div>", null, false));
    }

    @Test void aMissingValueDoesNotMakeALinkLeaveTheSite() throws Exception {
        String template = "<a href=\"/{a}/{b}\">x</a><form action=\"/{a}{b}/{b}\"></form><script src=\"/{a}/{b}.js\"></script>";
        assertEquals("<a href=\"/evil.com\">x</a><form action=\"/evil.com/evil.com\"></form><script src=\"/evil.com.js\"></script>",
                demo("String a, String b", template, null, "evil.com"));
        assertEquals("<a href=\"/c/d\">x</a><form action=\"/cd/d\"></form><script src=\"/c/d.js\"></script>", demo("String a, String b", template, "c", "d"));
        for (String address : List.of("//{a}/x.js", "https://{a}/x.js", "HTTPS://cdn.{a}", "https://{a}:8080/x.js")) {
            rejected("String a", "<script src=\"" + address + "\"></script>", "starts with a fixed path");
        }
        rejected("String a", "<base href=\"//{a}/\">", "starts with a fixed path");
        assertEquals("<script src=\"https://cdn.example.com/a.js\"></script>", demo("String a", "<script src=\"https://cdn.example.com/{a}.js\"></script>", "a"));
    }

    /** What a component is given is text where it is shown, and an address, encoded as if written there, where it is one. */
    @Test void aValueInAnAddressGivenToAComponentStaysInItsPlace() throws Exception {
        String link = "<params to/><a href=\"{to}\" title=\"{to}\">x</a>";
        String[][] cases = {
                {"/{x}", "/evil.com", "/%2Fevil.com"}, {"/{x}", "\\evil.com", "/%5Cevil.com"}, {"/{x}", "", "/"}, {"/{x}/{x}", "", "/"},
                {"/o/{x}?q={x}", "a b&c", "/o/a%20b%26c?q=a%20b%26c"}, {"/o/{x}", "..", "/o/%252E%252E"}, {"{x}/edit", "/o", "/o/edit"},
                {"{x}/edit", "/", "/edit"}, {"{x}", "/o?a=1", "/o?a=1"}, {"{x}", "javascript:alert(1)", "about:invalid"},
                {"java{x}", "script:alert(1)", "javascript%3Aalert%281%29"}};
        for (String[] one : cases) {
            Compile c = compile(Map.of("demo", "<sm-link to=\"" + one[0] + "\"/>", "components/link", link),
                    "@View(\"demo\") public record Demo(String x) { }").expectSuccess();
            String html = html(c, "Demo", one[1]);
            assertTrue(html.startsWith("<a href=\"" + one[2] + "\" "), one[0] + " with " + one[1] + ": " + html);
            assertTrue(html.contains("title=\"" + one[0].replace("{x}", one[1]).replace("&", "&amp;") + "\""), "shown as it is: " + html);
        }
    }

    @Test void anAddressGoesThroughSeveralComponents() throws Exception {
        Map<String, String> templates = Map.of(
                "demo", "<sm-card to=\"/{x}\" base=\"/\"/><sm-many to=\"/{x}\" all=\"{all}\"/>",
                // passed on, with a fallback, made longer, as data, and after a base that is only a slash
                "components/card", "<params to base/><sm-link to=\"{to}\"/><sm-link to=\"{to or '/none'}\"/><sm-link to=\"{to}/edit\"/>"
                        + "<a href=\"{to}/edit?from={to}\">x</a><a href=\"{base}/{to}\">x</a><b sm-if=\"to == '//evil.com'\">text</b>",
                "components/link", "<params to/><a href=\"{to}\">{to}</a>",
                // a name of its own hides the parameter
                "components/many", "<params to all/><a sm-each=\"to : all\" href=\"{to}\">x</a>");
        Compile c = compile(templates, "@View(\"demo\") public record Demo(String x, List<String> all) { }").expectSuccess();
        assertEquals("<a href=\"/%2Fevil.com\">//evil.com</a><a href=\"/%2Fevil.com\">//evil.com</a><a href=\"/%2Fevil.com/edit\">//evil.com/edit</a>"
                        + "<a href=\"/%2Fevil.com/edit?from=%2F%2Fevil.com\">x</a><a href=\"/%2F%2Fevil.com\">x</a><b>text</b><a href=\"/a?b=1\">x</a>",
                html(c, "Demo", "/evil.com", List.of("/a?b=1")));
        assertTrue(html(c, "Demo", "", List.of()).contains("<a href=\"/edit?from=%2F\">x</a>"), "an empty value does not make /edit a site");
    }

    @Test void aComponentGetsTextAndMayHoldItsOwnKind() throws Exception {
        String box = "<params title=\"\"/><div title=\"{title}\"><slot/></div>";
        Compile c = compile(Map.of("demo", "<sm-box title=\"&#233; &#xE9; {name} &amp;lt; &nbsp;&apos;\"><sm-box>{name}</sm-box></sm-box>", "components/box", box),
                "@View(\"demo\") public record Demo(String name) { }").expectSuccess();
        assertEquals("<div title=\"\u00e9 \u00e9 a &amp;lt; \u00a0&#39;\"><div title=\"\">a</div></div>", html(c, "Demo", "a"));
        Compile named = compile(Map.of("demo", "<sm-box title=\"Caf&eacute;\"/>", "components/box", box), "@View(\"demo\") public record Demo(String name) { }");
        assertTrue(!named.ok && named.errors().contains("instead of &eacute;"), named.errors());
        for (var recursive : List.of(Map.of("demo", "<sm-box/>", "components/box", "<sm-box/>"),
                Map.of("demo", "<sm-a/>", "components/a", "<sm-box><sm-a/></sm-box>", "components/box", box))) {
            Compile r = compile(recursive, "@View(\"demo\") public record Demo(String name) { }");
            assertTrue(!r.ok && r.errors().contains("a component includes itself"), r.errors());
        }
    }

    @Test void numbersWithoutAnEndAndValuesOfOtherKindsAreNoError() throws Exception {
        assertEquals("true|false|||false|true", demo("double a, double b, java.math.BigDecimal d", "{a / b > 1}|{a / b < 1}|{d + a / b}|{d * (b / b)}|{b / b == b / b}|{a / b == a / b}",
                1.0, 0.0, new java.math.BigDecimal("2")));
        assertEquals("|", demo("Double r, String[] none", "<b sm-if=\"r > 1 or r <= 1\">x</b>|<b sm-if=\"none\">x</b>", Double.NaN, new String[0]));
        rejected("java.time.LocalDate d", "{d > '2024-01-01'}", "two values of the same kind");
        rejected("java.time.LocalDate d, java.time.LocalDateTime t", "{d < t}", "two values of the same kind");
        assertEquals("true|true", demo("java.time.LocalDate d, java.time.LocalDate e, String s", "{d < e}|{s < 'b'}",
                java.time.LocalDate.of(2024, 1, 1), java.time.LocalDate.of(2024, 1, 2), "a"));
    }

    @Test void aPathToAHiddenFieldIsNotSentEither() throws Exception {
        for (String field : List.of("passwordHash", "token", "own")) {
            Compile c = compile(Map.of("demo", "<script>\n// @page row." + field + "\nconst x = '';\n</script>"),
                    "public interface Account { @io.github.b077as.json.annotation.JsonIgnore String token(); }",
                    "public record Row(String passwordHash, String token, @io.github.b077as.json.annotation.JsonIgnore String own) implements Account { }",
                    "@View(\"demo\") public record Demo(Row row) { }");
            assertTrue(!c.ok && c.errors().contains("templates/demo.html:2: // @page: row." + field + " is hidden from JSON"), c.errors());
        }
        Compile bean = compile(Map.of("demo", "<script>\n// @page bean.pin\nconst x = '';\n</script>"),
                "public class Bean { @io.github.b077as.json.annotation.JsonIgnore public String getPin() { return \"\"; } }",
                "@View(\"demo\") public record Demo(Bean bean) { }");
        assertTrue(!bean.ok && bean.errors().contains("is hidden from JSON"), bean.errors());
    }

    /** An e-mail written by a job has no request to take the zone from. */
    @Test void aPageOutsideARequestIsInTheSameTimeZone() throws Exception {
        Compile c = compile(Map.of("demo", "{at | time:'HH:mm'}"), "@View(\"demo\") public record Demo(java.time.Instant at) { }").expectSuccess();
        Object page = c.type("t.Demo").getDeclaredConstructors()[0].newInstance(java.time.Instant.parse("2026-01-01T12:00:00Z"));
        for (String[] zone : new String[][] {{"Asia/Tokyo", "21:00"}, {"America/New_York", "07:00"}}) {
            try (Container app = c.app("t.MainWiring").property("pages.zone", zone[0]).start()) {
                assertEquals(zone[1], app.get(io.github.b077as.summer.core.PageRenderer.class).html(page, java.util.Locale.ENGLISH).strip());
            }
        }
    }

    /** What the compiler cannot tell is looked at when the page is written. */
    @Test void noWholeObjectIsPrinted() throws Exception {
        Compile c = compile(Map.of("demo", "{thing or 'none'}"), "public record Account(String name, String passwordHash) { }",
                "@View(\"demo\") public record Demo(Account thing) { }").expectSuccess();
        assertEquals("none", html(c, "Demo", (Object) null));
        Object account = c.type("t.Account").getDeclaredConstructors()[0].newInstance("ann", "SECRET");
        var refused = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class, () -> html(c, "Demo", account));
        assertTrue(refused.getCause().getMessage().contains("cannot print a Account"), String.valueOf(refused.getCause()));
        assertEquals("7 a RED", demo("Object n, Map<String, Object> more, Color c", "{n or 'none'} {more.x} {c or 'none'}", 7, Map.of("x", "a"), null)
                .replace("none", "RED"));
    }

    @Test void aLessThanSignInTextStartsNoTag() throws Exception {
        assertEquals("&lt;script src=//evil 5 &lt; 6 &lt;3 <b>&lt;img</b>", demo("String x, String y", "<{x} 5 < 6 <3 <b><<block>{y}</block></b>",
                "script src=//evil", "img"));
    }

    /** {@code 1e30000000} is ten characters, and thirty megabytes written out. */
    @Test void aNumberIsNotWrittenOutWhateverItsSize() throws Exception {
        var vast = new java.math.BigDecimal("1e30000000");
        assertEquals("1E+30000000|1E+30000000|", demo("java.math.BigDecimal n", "{n}|{n | number}|{n + 1}", vast));
        assertEquals("1000.50|1,000.5|1001.50", demo("java.math.BigDecimal n", "{n}|{n | number}|{n + 1}", new java.math.BigDecimal("1000.50")));
        Compile c = compile(Map.of("demo", "{n}"), "@View(\"demo\") public record Demo(java.math.BigDecimal n) { }",
                "@Controller public class Pages { @Get(\"/n\") Demo n(java.math.BigDecimal n) { return new Demo(n); }"
                        + " @Get(\"/i\") String i(java.math.BigInteger i) { return \"ok\"; } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            assertEquals("12.50", InProcess.get("/n?n=12.50").send(h).text());
            for (String bad : List.of("/n?n=1e30000000", "/n?n=1e-30000000", "/n?n=1e2147483647", "/n?n=" + "9".repeat(1001), "/i?i=" + "9".repeat(1001))) {
                assertEquals(400, InProcess.get(bad).send(h).status(), bad.substring(0, 12));
            }
        }
    }

    /** The JDK keeps what it computes for each locale: endless ones, made of what requests say, once filled the memory. */
    @Test void aRequestPicksALocaleAndMakesNone() throws Exception {
        Compile c = compile(Map.of("demo", "{lang()}"), "@View(\"demo\") public record Demo() { }",
                "@Controller public class Pages { @Get(\"/\") Demo n() { return new Demo(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            for (String[] one : new String[][] {{"de-CH,de;q=0.9", "de-CH"}, {"it", "it"}, {"zh-Hant-TW", "zh-Hant-TW"}, {"de-x-a1b2c3", "de"}, {"de-QX", "de"},
                    {"de-CH-variant1-u-nu-thai", "de-CH"}, {"qxz-ZZ", "en"}, {"*", "en"}, {"", "en"}, {"-", "en"}, {"de" + "-a1".repeat(5000), "en"}}) {
                assertEquals(one[1], InProcess.get("/").header("Accept-Language", one[0]).send(h).text(), one[0].substring(0, Math.min(30, one[0].length())));
            }
        }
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

    /** htmx 4 runs a question that starts with js:, and an address may stand in an attribute with a suffix. */
    @Test void aValueNeverBecomesCodeForHtmx() throws Exception {
        String js = "js:alert(1)";
        assertEquals("<a hx-confirm=\" js:alert(1)\">x</a>", demo("String name", "<a hx-confirm=\"{name}\">x</a>", js));
        assertEquals("<a hx-confirm=\" javascript:alert(1)\">x</a>", demo("String name", "<a hx-confirm=\"{name}\">x</a>", "javascript:alert(1)"));
        assertEquals("<a hx-confirm=\" js:alert(1)\">x</a>", demo("String a, String b", "<a hx-confirm=\"{a}{b}\">x</a>", "js", ":alert(1)"));
        assertEquals("<a hx-confirm=\"Delete js:alert(1)?\">x</a>", demo("String name", "<a hx-confirm=\"Delete {name}?\">x</a>", js));
        assertEquals("<a>x</a>", demo("String name", "<a hx-confirm=\"{name}\">x</a>", (Object) null));
        for (String attribute : List.of("hx-get", "hx-get:inherited", "data-hx-post", "hx-action", "hx-query")) {
            assertEquals("<a " + attribute + "=\"about:invalid\">x</a>", demo("String name", "<a " + attribute + "=\"{name}\">x</a>", js));
        }
    }

    @Test void controllersReturnPagesAndHtmxGetsAFragment() throws Exception {
        Compile c = compile(Map.of("list", LIST), APP).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var whole = InProcess.get("/list?q=a&page=2").send(h);
            assertEquals("text/html; charset=utf-8", whole.header("Content-Type"));
            assertTrue(whole.text().startsWith("<html><body><h1>T</h1><div id=\"rows\"><p>row11</p>"), whole.text());
            assertTrue(whole.text().contains("<a href=\"/list?q=a&amp;page=3\" hx-get=\"/list?q=a&amp;page=3\" hx-target=\"#rows\""), whole.text());
            var part = InProcess.get("/list").header("HX-Request", "true").header("HX-Target", "div#rows").send(h).text();
            assertTrue(part.startsWith("<div id=\"rows\"><p>row1</p>") && part.endsWith("</nav></div>"), part);
            var unknown = InProcess.get("/list").header("HX-Request", "true").header("HX-Target", "div#nope").send(h).text();
            assertTrue(unknown.startsWith("<html>"), unknown);
            var noId = InProcess.get("/list").header("HX-Request", "true").header("HX-Target", "rows").send(h).text();
            assertTrue(noId.startsWith("<html>"), noId);      // an element <rows> without an id, not the fragment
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
