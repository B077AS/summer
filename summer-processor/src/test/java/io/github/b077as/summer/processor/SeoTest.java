package io.github.b077as.summer.processor;

import io.github.b077as.json.Json77;
import io.github.b077as.json.JsonObject;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.PageRenderer;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What every page has, and what search engines read: {@code @EveryPage}, {@code <sm-seo>}, structured data, {@code url()}, sitemaps, moved pages. */
class SeoTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.pages.*; import io.github.b077as.summer.http.*; ";
    private static final String APP = "@App @Use(Pages.class) public class Main { }";
    private static final String URL = "https://example.com";
    private static final List<String> HOSTILE = List.of("</script><script>alert(1)</script>", "\"'&{x}\\", "<!--<script>", "a\u2028b\u2029c\nd\te\u0000", "]]>--></title>", "é漢😀");

    private Compile compile(String app, Map<String, String> templates, String... types) throws IOException {
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        for (var t : templates.entrySet()) c.resource("templates/" + t.getKey() + ".html", t.getValue());
        List<String> all = new ArrayList<>(List.of(IMPORTS + app));
        for (String type : types) all.add(IMPORTS + type);
        return c.sources("t", all.toArray(String[]::new));
    }

    /** One view {@code Demo}, whose fields a route at {@code /demo} takes from the query. */
    private Compile demo(String fields, String template, String... types) throws IOException {
        List<String> all = new ArrayList<>(List.of(types));
        StringBuilder names = new StringBuilder();
        for (String field : fields.split(", ")) names.append(names.isEmpty() ? "" : ", ").append(field.substring(field.lastIndexOf(' ') + 1));
        all.add("@View(\"demo\") public record Demo(" + fields + ") { }");
        String docs = fields.equals("String x") ? " @Get(\"/docs/{slug}\") Demo docs(String slug) { return new Demo(slug); }" : "";
        all.add("@Controller public class Routes { @Get(\"/demo\") Demo demo(" + fields + ") { return new Demo(" + names + "); }" + docs + " }");
        return compile(APP, Map.of("demo", template), all.toArray(String[]::new));
    }

    private void rejected(String template, String message, String... types) throws IOException {
        Compile c = demo("String x", template, types);
        assertFalse(c.ok, "accepted: " + template);
        assertTrue(c.errors().contains(message), () -> "expected <" + message + "> in\n" + c.errors());
    }

    private static Container start(Compile c, String... properties) throws Exception {
        var builder = c.app("t.MainWiring").property("web.url", URL).property("server.enabled", "false");
        for (int i = 0; i < properties.length; i += 2) builder.property(properties[i], properties[i + 1]);
        return builder.start();
    }

    private static InProcess.Result get(Container app, String path) throws Exception {
        return InProcess.get(path).header("Accept", "text/html").send(app.get(Handler.class));
    }

    private static String encode(String s) { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }

    // ---- @EveryPage

    private static final String SITE = "@EveryPage(\"site\") public class SiteInfo { private int calls; public String version() { return \"1.\" + ++calls; }"
            + " public Optional<String> note() { return Optional.empty(); } public List<Link> links() { return List.of(new Link(\"/a\", \"A&B\")); } }";
    private static final String LINK = "public record Link(String to, String name) { }";

    @Test void whatEveryPageHasIsThereWithoutBeingPassed() throws Exception {
        Compile c = compile(APP, Map.of("home", "<sm-layout>{site.version}</sm-layout>",
                        "components/layout", "<nav sm-if=\"site.links\"><a sm-each=\"l : site.links\" href=\"{l.to}\">{l.name}</a></nav><b>{site.note or 'none'}</b><slot/>",
                        "oops", "<i>{site.version}</i>{code}", "plain", "<p>{x}</p>",
                        "script", "<script>\n// @page site.links\nconst links = [{ to: \"\" }];\n</script>"),
                SITE, LINK, "@View(\"home\") public record Home() { }", "@View(\"oops\") public record Oops(int code) { }", "@View(\"plain\") public record Plain(String x) { }",
                "@View(\"script\") public record Script() { }",
                "@Controller public class C { @Get(\"/\") Home home() { return new Home(); } @Get(\"/plain\") Plain plain() { return new Plain(\"p\"); }"
                        + " @Get(\"/script\") Script script() { return new Script(); } @Catch Oops oops(HttpError e) { return new Oops(e.status().code()); } }").expectSuccess();
        try (Container app = start(c)) {
            assertEquals("<nav><a href=\"/a\">A&amp;B</a></nav><b>none</b>1.1", get(app, "/").text());
            assertEquals("<p>p</p>", get(app, "/plain").text());
            assertEquals("<i>1.2</i>404", get(app, "/nowhere").text());          // the page before did not ask
            assertTrue(get(app, "/script").text().contains("[{\"to\":\"\\u002fa\"}]") || get(app, "/script").text().contains("[{\"to\":\"/a\"}]"));
            Object home = c.type("t.Home").getConstructors()[0].newInstance();
            assertTrue(app.get(PageRenderer.class).html(home, Locale.ENGLISH).endsWith("1.3"));
            try (Container other = start(c)) {
                assertTrue(get(other, "/").text().endsWith("1.1"), "each application has its own");
            }
            var alone = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> c.type("t.Home_View").getMethod("html", c.type("t.Home")).invoke(null, home));
            assertTrue(alone.getCause().getMessage().contains("PageRenderer"), alone.getCause().getMessage());
        }
    }

    @Test void anErrorPageHasItEvenWhenAFilterFailed() throws Exception {
        Compile c = compile(APP, Map.of("oops", "{site.version}"), SITE, LINK, "@View(\"oops\") public record Oops() { }",
                "@Component @Order(-1000) public class Broken implements Filter { @Override public void filter(Exchange e, Next n) { throw new Forbidden(\"no\"); } }",
                "@Controller public class C { @Get(\"/\") String home() { return \"\"; } @Catch Oops oops(HttpError e) { return new Oops(); } }").expectSuccess();
        try (Container app = start(c)) {
            var answer = get(app, "/");
            assertEquals(403, answer.status());
            assertEquals("1.1", answer.text());
        }
    }

    @Test void settingsAndComponentsThatNeedOthersCanBeOnEveryPage() throws Exception {
        Compile c = compile(APP, Map.of("home", "{links.github} {info.where} {info.sent}"),
                "@EveryPage(\"links\") @Config(\"links\") public record Links(String github) { }",
                "@EveryPage(\"info\") public class Info { private final Links links; private final PageRenderer pages; "
                        + "public Info(Links links, PageRenderer pages) { this.links = links; this.pages = pages; } "
                        + "public String where() { return links.github().toUpperCase(Locale.ROOT); } public boolean sent() { return pages != null; } }",
                "@View(\"home\") public record Home() { }", "@Controller public class C { @Get(\"/\") Home home() { return new Home(); } }").expectSuccess();
        try (Container app = start(c, "links.github", "https://git.example")) {
            assertEquals("https://git.example HTTPS://GIT.EXAMPLE true", get(app, "/").text());
        }
    }

    @Test void oneThatIsSwitchedOffShowsNothing() throws Exception {
        Compile c = compile(APP, Map.of("home", "<b sm-if=\"ads.text\">{ads.text}</b>-"),
                "@EveryPage(\"ads\") @When(property = \"ads.on\", is = \"true\") public class Ads { public String text() { return \"buy\"; } }",
                "@View(\"home\") public record Home() { }", "@Controller public class C { @Get(\"/\") Home home() { return new Home(); } }").expectSuccess();
        try (Container off = start(c); Container on = start(c, "ads.on", "true")) {
            assertEquals("-", get(off, "/").text());
            assertEquals("<b>buy</b>-", get(on, "/").text());
        }
    }

    @Test void aNameMeansOneThing() throws Exception {
        rejected("{site.versoin}", "SiteInfo has no versoin", SITE, LINK);
        rejected("{sit.version}", "known here: x, site", SITE, LINK);
        rejected("{site}", "cannot print a SiteInfo", SITE, LINK);
        rejected("<p sm-each=\"site : site.links\">x</p>", "site is what every page has from SiteInfo", SITE, LINK);
        rejected("{x}", "x is what every page has from Other", "@EveryPage(\"x\") public class Other { }");
        rejected("a", "@EveryPage: SiteInfo is already called site", SITE, LINK, "@EveryPage(\"site\") public class Zwei { }");
        for (String taken : List.of("user", "url", "or", "msg")) rejected("a", "already means something", "@EveryPage(\"" + taken + "\") public class Other { }");
        rejected("a", "is not a name", "@EveryPage(\"my-site\") public class Other { }");
        rejected("a", "take Provider<T>", "@EveryPage(\"other\") @PerRequest public class Other { }");
        Compile c = compile(APP, Map.of("home", "<sm-box site=\"a\"/>", "components/box", "<params site/>{site}"), SITE, LINK,
                "@View(\"home\") public record Home() { }");
        assertTrue(c.errors().contains("components/box.html:1: site is what every page has"), c.errors());
        Compile without = compile("@App public class Main { }", Map.of("home", "{site.version}"), SITE, LINK, "@View(\"home\") public record Home() { }");
        assertTrue(without.errors().contains("add @Use(Pages.class)"), without.errors());
    }

    /** An IDE compiles only what changed. */
    @Test void aPageCompiledAloneStillKnowsIt() throws Exception {
        Compile c = compile(APP, Map.of("home", "{site.version}"), SITE, LINK, "@View(\"home\") public record Home() { }",
                "@Controller public class C { @Get(\"/\") Home home() { return new Home(); } }").expectSuccess();
        c.resource("templates/home.html", "new {site.version}");
        for (String stale : List.of("Home_View", "MainWiring")) java.nio.file.Files.delete(c.out.resolve("t/" + stale + ".class"));
        for (String stale : List.of("Home_View", "MainWiring")) java.nio.file.Files.delete(c.out.resolve("t/" + stale + ".java"));
        c.sources("t", IMPORTS + "@View(\"home\") public record Home() { }").expectSuccess();
        try (Container app = start(c)) {
            assertEquals("new 1.1", get(app, "/").text());
        }
    }

    // ---- url() and <sm-seo>

    @Test void theAddressIsTheConfiguredOneWhateverTheRequestSays() throws Exception {
        Compile c = demo("String x", "<html><head><sm-seo title=\"{x} - Docs\" description=\"About {x}\" image=\"/og.png\" site=\"Docs\"/></head>"
                + "<body><a href=\"{url('/a b')}\">{url('/' + x)}</a></body></html>").expectSuccess();
        try (Container app = start(c)) {
            Handler h = app.get(Handler.class);
            String html = InProcess.get("/docs/tray?utm=1").header("Host", "evil.example").header("X-Forwarded-Host", "evil.example").send(h).text();
            assertEquals("""
                    <html><head><title>tray - Docs</title>
                    <meta name="description" content="About tray">
                    <meta name="robots" content="max-image-preview:large">
                    <link rel="canonical" href="https://example.com/docs/tray">
                    <meta property="og:type" content="website">
                    <meta property="og:site_name" content="Docs">
                    <meta property="og:url" content="https://example.com/docs/tray">
                    <meta property="og:title" content="tray - Docs">
                    <meta property="og:description" content="About tray">
                    <meta property="og:image" content="https://example.com/og.png">
                    <meta name="twitter:card" content="summary_large_image">
                    </head><body><a href="https://example.com/a%20b">https://example.com/tray</a></body></html>""", html);
            assertFalse(html.contains("evil"));
            assertTrue(get(app, "/docs/%74ray").text().contains("rel=\"canonical\" href=\"https://example.com/docs/tray\""), "one page, one address");
            assertTrue(get(app, "/docs/caf%c3%a9%2Fx%3F").text().contains("rel=\"canonical\" href=\"https://example.com/docs/caf%C3%A9%2Fx%3F\""));
        }
    }

    @Test void hostileValuesStayInTheirPlace() throws Exception {
        Compile c = demo("String x", "<html><head><sm-seo title=\"{x}\" description=\"{x}\" site=\"{x}\" type=\"{x}\" image=\"{x}\" path=\"/p/{x}\"/></head></html>").expectSuccess();
        try (Container app = start(c)) {
            for (String x : HOSTILE) {
                String html = get(app, "/demo?x=" + encode(x)).text();
                assertFalse(html.contains("<script") || html.contains("--></title>") || html.contains("<!--"), html);
                assertEquals(1, html.split("</title>", -1).length - 1, html);
                assertFalse(html.contains("og:image"), html);       // none of them is an address
                String canonical = html.replaceAll("(?s).*rel=\"canonical\" href=\"([^\"]*)\".*", "$1").replace("&#39;", "'").replace("&amp;", "&");
                assertEquals("example.com", java.net.URI.create(canonical).getHost(), canonical);
            }
            for (String image : List.of("javascript:alert(1)", "data:text/html,x", " https://x", "ftp://x")) assertFalse(get(app, "/demo?x=" + encode(image)).text().contains("og:image"));
            assertTrue(get(app, "/demo?x=" + encode("https://cdn.example/a.png")).text().contains("content=\"https://cdn.example/a.png\""));
        }
    }

    @Test void aPathThatIsNoPathOfThisSiteIsRefused() throws Exception {
        Compile c = demo("String x", "{url(x)}").expectSuccess();
        try (Container app = start(c)) {
            for (String x : List.of("@evil.example/", ".evil.example", "https://evil.example", "", ":80")) {
                assertEquals(500, get(app, "/demo?x=" + encode(x)).status(), x);
            }
            assertEquals(URL + "//evil.example", get(app, "/demo?x=" + encode("//evil.example")).text());
            assertEquals(URL + "/a%5C%22%3C%25?b=c&amp;d#e", get(app, "/demo?x=" + encode("/a\\\"<%?b=c&d#e")).text());
        }
    }

    @Test void aPageThatIsNotToBeFoundNamesNoAddress() throws Exception {
        String head = "<html><head><sm-seo title=\"{x}\" noindex=\"{x == 'secret'}\"/></head></html>";
        Compile c = compile(APP, Map.of("demo", head, "always", "<html><head><sm-seo title=\"t\" noindex/></head></html>"),
                "@View(\"demo\") public record Demo(String x) { }", "@View(\"always\") public record Always() { }",
                "@Controller public class C { @Get(\"/{x}\") Demo demo(String x) { if (x.equals(\"boom\")) throw new NotFound(\"gone\"); return new Demo(x); }"
                        + " @Get(\"/a/always\") Always always() { return new Always(); } @Catch Demo oops(HttpError e) { return new Demo(\"error\"); } }").expectSuccess();
        try (Container app = start(c)) {
            assertTrue(get(app, "/open").text().contains("canonical"));
            assertFalse(get(app, "/open").text().contains("robots"));
            for (String path : List.of("/secret", "/boom", "/no/where", "/a/always")) {
                String html = get(app, path).text();
                assertTrue(html.contains("<meta name=\"robots\" content=\"noindex\">"), path + html);
                assertFalse(html.contains("canonical") || html.contains("og:url"), path + html);
            }
        }
    }

    @Test void withoutTheAddressItDoesNotStart() throws Exception {
        String[] pages = {"{url('/x')}{x}", "<html><head><sm-seo title=\"{x}\"/></head></html>"};
        for (String page : pages) {
            Compile c = demo("String x", page).expectSuccess();
            var e = assertThrows(Exception.class, () -> c.app("t.MainWiring").property("server.enabled", "false").start());
            assertTrue(String.valueOf(e.getMessage() + e.getCause()).contains("set web.url"), String.valueOf(e));
        }
        Compile c = demo("String x", pages[0]).expectSuccess();
        for (String wrong : List.of("example.com", "ftp://example.com", "https://a:b@example.com", "https://example.com/?a", "https://", "https://exa mple.com")) {
            assertThrows(Exception.class, () -> start(c, "web.url", wrong).close(), wrong);
        }
        for (String fine : List.of("https://example.com/", "http://localhost:8080", "https://example.com/shop/")) start(c, "web.url", fine).close();
        demo("String x", "{x}").expectSuccess().app("t.MainWiring").property("server.enabled", "false").start().close();
    }

    @Test void eachSiteHasItsOwnAddress() throws Exception {
        Compile c = compile("@App @Site(\"blog\") @Use({Pages.class, io.github.b077as.summer.starter.ServerModule.class}) public class Main { }",
                Map.of("demo", "<html><head><sm-seo title=\"t\"/></head>{url('/x')}</html>"), "@View(\"demo\") public record Demo() { }",
                "@Controller public class A { private final PageRenderer pages; public A(PageRenderer pages) { this.pages = pages; }"
                        + " @Get(\"/\") Demo home() { return new Demo(); } @Get(\"/mail\") String mail() { return pages.html(new Demo(), Locale.ENGLISH); } }",
                "@Controller(site = \"blog\") public class B { private final PageRenderer pages; public B(PageRenderer pages) { this.pages = pages; }"
                        + " @Get(\"/\") Demo home() { return new Demo(); } @Get(\"/mail\") String mail() { return pages.html(new Demo(), Locale.ENGLISH); }"
                        + " @Get(\"/sitemap.xml\") Sitemap map() { return new Sitemap().add(\"/\"); } }").expectSuccess();
        String[] settings = {"server.sites.blog.port", "0", "web.sites.blog.url", "https://blog.example"};
        var missing = assertThrows(Exception.class, () -> start(c, "server.sites.blog.port", "0"));
        assertTrue(String.valueOf(missing.getMessage() + missing.getCause()).contains("web.sites.blog.url"), String.valueOf(missing));
        try (Container app = start(c, settings)) {
            Handler main = app.get(Handler.class);
            assertTrue(InProcess.get("/").send(main).text().contains("https://example.com/x"));
            assertTrue(InProcess.get("/mail").send(main).text().contains("https://example.com/x"));
            Handler blog = app.get(io.github.b077as.summer.starter.WebServer.class).handler("blog");
            assertTrue(InProcess.get("/").send(blog).text().contains("<link rel=\"canonical\" href=\"https://blog.example/\">"));
            assertTrue(InProcess.get("/mail").send(blog).text().contains("https://blog.example/x"), InProcess.get("/mail").send(blog).text());
            assertTrue(InProcess.get("/sitemap.xml").send(blog).text().contains("<loc>https://blog.example/</loc>"));
        }
    }

    @Test void whatSeoDoesNotAccept() throws Exception {
        rejected("<html><head></head><body><sm-seo title=\"t\"/></body></html>", "belongs in <head>");
        rejected("<html><head><sm-seo/></head></html>", "needs title");
        rejected("<html><head><sm-seo title=\"t\" descripton=\"x\"/></head></html>", "has no descripton; it has: title, description");
        rejected("<html><head><title>a</title><sm-seo title=\"t\"/></head></html>", "title twice");
        rejected("<html><head><sm-seo title=\"t\"/><title>a</title></head></html>", "title twice");
        rejected("<html><head><sm-seo title=\"t\" image=\"og.png\"/></head></html>", "starts with /");
        rejected("<html><head><sm-seo title=\"t\" path=\"//{x}\" noindex=\"yes\"/></head></html>", "write noindex alone");
        rejected("<html><head><sm-seo title=\"t\">more</sm-seo></head></html>", "holds nothing");
        rejected("{url('docs')}", "takes a path of this site");
        rejected("{url(5)}", "takes a path of this site");
    }

    // ---- structured data

    private static String data(String html) {
        assertEquals(1, html.split("</script", -1).length - 1, html);
        assertFalse(html.contains("<!--"), html);
        return html.substring(html.indexOf('>') + 1, html.indexOf("</script"));
    }

    @Test void structuredDataIsJsonWhateverTheValues() throws Exception {
        Compile c = demo("String x, Optional<String> y, int n", """
                <script type="application/ld+json">
                { "@context": "https://schema.org", "@type": "TechArticle", "headline": "{x}", "alternateName": "{y}", "url": "https://e.com/{y}#a",
                  "n": "{n}", "yes": "{n > 1}", "fixed": [1, -2.5e3, true, null, "a\\"b\\u00e9 \\{x} </x>"], "tags": ["{y}", "{x}", "{y}", "z"],
                  "author": { "name": "{y}", "@type": "Person" }, "none": { "a": "{y}", "b": "{y}" }, "text": "n is {n | number:'0.00'}, {x}" }
                </script>""").expectSuccess();
        try (Container app = start(c)) {
            for (String x : HOSTILE) {
                String json = data(get(app, "/demo?n=2&x=" + encode(x)).text());
                JsonObject o = (JsonObject) Json77.builder().build().parse(json);
                assertEquals(x, text(o, "headline"));
                assertEquals("n is 2.00, " + x, text(o, "text"));
                assertTrue(json.contains("\"n\":2,\"yes\":true,\"fixed\":[1,-2.5e3,true,null,\"a\\\"bé {x} \\u003c/x\\u003e\"]"), json);
                assertTrue(o.opt("alternateName").isEmpty() && o.opt("url").isEmpty(), json);
                assertTrue(json.contains("\"author\":{\"@type\":\"Person\"},\"none\":{}"), json);
                assertTrue(json.contains("\"tags\":[\"") && json.contains("\",\"z\"]"), json);
            }
            String all = data(get(app, "/demo?n=1&x=q&y=w").text());
            assertTrue(all.contains("\"url\":\"https://e.com/w#a\"") && all.contains("\"tags\":[\"w\",\"q\",\"w\",\"z\"]") && all.contains("\"none\":{\"a\":\"w\",\"b\":\"w\"}"), all);
        }
    }

    private static String text(JsonObject o, String key) { return (String) Json77.builder().build().bind(o.opt(key).orElseThrow(), String.class); }

    /** Every pattern of present and missing members gives JSON: the commas are the hard part. */
    @Test void anyMemberMayBeMissing() throws Exception {
        String member = "\"{%s}\"";
        StringBuilder fields = new StringBuilder(), object = new StringBuilder(), list = new StringBuilder(), late = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            fields.append(i == 0 ? "" : ", ").append("Optional<String> v").append(i);
            object.append(i == 0 ? "" : ",").append("\"k").append(i).append("\":").append(member.formatted("v" + i));
            list.append(i == 0 ? "" : ",").append(member.formatted("v" + i));
            late.append(i == 0 ? "" : ",").append(i == 2 ? "\"c\"" : member.formatted("v" + i));
        }
        Compile c = demo(fields.toString(), "<script type=\"application/ld+json\">{\"o\":{" + object + "},\"l\":[" + list + "],\"m\":[" + late + "]}</script>").expectSuccess();
        try (Container app = start(c)) {
            for (int mask = 0; mask < 16; mask++) {
                StringBuilder query = new StringBuilder("/demo?"), o = new StringBuilder(), l = new StringBuilder(), m = new StringBuilder();
                for (int i = 0; i < 4; i++) {
                    boolean there = (mask >> i & 1) == 1;
                    if (there) {
                        query.append("v").append(i).append("=").append(i).append("&");
                        o.append(o.isEmpty() ? "" : ",").append("\"k").append(i).append("\":\"").append(i).append('"');
                        l.append(l.isEmpty() ? "" : ",").append('"').append(i).append('"');
                    }
                    if (there || i == 2) m.append(m.isEmpty() ? "" : ",").append(i == 2 ? "\"c\"" : "\"" + i + "\"");
                }
                assertEquals("{\"o\":{" + o + "},\"l\":[" + l + "],\"m\":[" + m + "]}", data(get(app, query.toString()).text()));
            }
        }
    }

    @Test void randomTextComesBackAsItWas() throws Exception {
        Compile c = demo("String x", "<script type=\"application/ld+json\">{\"a\":\"{x}\",\"b\":\"<{x}>\"}</script>").expectSuccess();
        var random = new Random(77);
        String parts = "<>/&\"'\\{}scriptSCRIPT!-\u2028\u2029\u0001\n\t é😀";
        int[] points = parts.codePoints().toArray();
        Json77 json = Json77.builder().build();
        try (Container app = start(c)) {
            var pages = app.get(PageRenderer.class);
            var constructor = c.type("t.Demo").getConstructors()[0];
            for (int n = 0; n < 5000; n++) {
                StringBuilder x = new StringBuilder();
                for (int i = random.nextInt(12) + 1; i > 0; i--) x.appendCodePoint(points[random.nextInt(points.length)]);
                JsonObject o = (JsonObject) json.parse(data(pages.html(constructor.newInstance(x.toString()), Locale.ENGLISH)));
                assertEquals(x.toString(), text(o, "a"));
                assertEquals("<" + x + ">", text(o, "b"));
            }
        }
    }

    @Test void whatIsNotJsonDoesNotCompile() throws Exception {
        String[][] wrong = {
                {"{ \"a\": 1, }", "a comma too many before }"}, {"{ \"a\": [1,] }", "a comma too many before ]"}, {"{ a: 1 }", "a name in quotes"},
                {"{ \"a\" 1 }", "a : is expected after \"a\""}, {"{ \"a\": 1 \"b\": 2 }", "a , or }"}, {"{ \"a\": 01 }", "not JSON: 01"},
                {"{ \"a\": 1, \"a\": 2 }", "\"a\" appears twice"}, {"{ \"a\": }", "a value is missing"}, {"{ \"a\": 1 } x", "after the JSON"},
                {"// hi\n{ }", "a JSON object"}, {"{ \"a\": //x\n1 }", "JSON has no comments"}, {"{ \"a\": \"b }", "never closed"}, {"{ \"a\": \"\\x\" }", "not an escape"},
                {"{ \"{x}\": 1 }", "a name cannot be an expression"}, {"{ \"a\": {x} }", "a name in quotes"}, {"{ \"a\": \"{x or \"b\"}\" }", "write text as '...'"},
                {"{ \"a\": \"{nope}\" }", "unknown name nope"}, {"{ \"a\": \"{x\" }", "write text as '...'"}, {"{ \"a\": \"\\u12g4\" }", "four hexadecimal"}, {"", "a JSON object"}, {"\"a\"", "a JSON object"}};
        for (String[] w : wrong) if (!w[0].isEmpty()) rejected("<script type=\"application/ld+json\">" + w[0] + "</script>", w[1]);
        rejected("<script type=\"application/ld+json\">\n{\n\"a\": \"{box}\" }</script>{x}", "demo.html:3: ", "@EveryPage(\"box\") public class Box { }");
        rejected("<script type=\"Application/LD+JSON\">{ a }</script>", "a name in quotes");
    }

    // ---- sitemap and moved pages

    @Test void aSitemapListsWhatWasAdded() throws Exception {
        Compile c = compile(APP, Map.of(), "@Controller public class C { @Get(\"/sitemap.xml\") Sitemap map(Optional<String> x) { var s = new Sitemap().add(\"/\")"
                + ".add(\"/docs/tray\", java.time.LocalDate.of(2026, 12, 25)).add(\"/none\", null); x.ifPresent(s::add); return s; }"
                + " @Get(\"/many\") Sitemap many() { var s = new Sitemap(); for (int i = 0; i <= 50000; i++) s.add(\"/\" + i); return s; } }").expectSuccess();
        var unset = assertThrows(Exception.class, () -> c.app("t.MainWiring").property("server.enabled", "false").start());
        assertTrue(String.valueOf(unset.getMessage() + unset.getCause()).contains("web.url"), String.valueOf(unset));
        try (Container app = start(c)) {
            var answer = get(app, "/sitemap.xml");
            assertEquals("application/xml", answer.header("Content-Type"));
            assertEquals("""
                    <?xml version="1.0" encoding="UTF-8"?>
                    <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                    <url><loc>https://example.com/</loc></url>
                    <url><loc>https://example.com/docs/tray</loc><lastmod>2026-12-25</lastmod></url>
                    <url><loc>https://example.com/none</loc></url>
                    </urlset>
                    """, answer.text());
            for (String x : HOSTILE) {
                byte[] xml = get(app, "/sitemap.xml?x=" + encode("/" + x + "?a=1&b='2'")).text().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                var document = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml));
                var pages = document.getElementsByTagName("loc");
                assertEquals(4, pages.getLength());
                assertEquals("example.com", java.net.URI.create(pages.item(3).getTextContent()).getHost());
            }
            assertEquals(500, get(app, "/sitemap.xml?x=" + encode("https://evil.example/")).status());
            assertEquals(500, get(app, "/many").status());
        }
    }

    @Test void aRouteMayAnswerWithARedirect() throws Exception {
        Compile c = compile(APP, Map.of(), "@Controller public class C { @Get(\"/old\") Redirect old() { return Redirect.permanent(\"/new#part\"); }"
                + " @Get(\"/now\") Redirect now() { return new Redirect(\"/new\"); } @Get(\"/to\") Redirect to(String x) { return Redirect.permanent(x); }"
                + " @Get(\"/gone\") HttpError gone() { return new HttpError(Status.of(410), \"gone\"); } }").expectSuccess();
        try (Container app = start(c)) {
            assertEquals(308, get(app, "/old").status());
            assertEquals("/new#part", get(app, "/old").header("Location"));
            assertEquals(303, get(app, "/now").status());
            assertEquals(410, get(app, "/gone").status());
            assertNull(get(app, "/gone").header("Location"));
            var scripted = InProcess.get("/old").header("HX-Request", "true").send(app.get(Handler.class));
            assertEquals(204, scripted.status());
            assertEquals("/new#part", scripted.header("HX-Redirect"));
            assertNotNull(get(app, "/now").header("Location"));
            for (String x : List.of("//evil.example", "https://evil.example", "/\\evil.example", "/a\r\nSet-Cookie: x=1", "")) {
                assertEquals(500, get(app, "/to?x=" + encode(x)).status(), x);
                assertNull(get(app, "/to?x=" + encode(x)).header("Location"), x);
            }
        }
    }
}
