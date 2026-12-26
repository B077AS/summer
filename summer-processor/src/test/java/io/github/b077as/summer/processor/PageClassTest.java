package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pages that are plain classes, and what a page shows only once. */
class PageClassTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.pages.*; import io.github.b077as.summer.http.*; ";
    private static final String APP = "@App @Use(Pages.class) public class Main { }";

    private Compile compile(boolean lombok, Map<String, String> templates, String... types) throws IOException {
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        if (lombok) c.withLombok();
        for (var t : templates.entrySet()) c.resource("templates/" + t.getKey() + ".html", t.getValue());
        List<String> all = new ArrayList<>(List.of(IMPORTS + APP));
        for (String type : types) all.add(IMPORTS + type);
        return c.sources("t", all.toArray(String[]::new));
    }

    private void rejected(String template, String message, String... types) throws IOException {
        Compile c = compile(false, Map.of("demo", template), types);
        assertFalse(c.ok, "accepted: " + template);
        assertTrue(c.errors().contains(message), () -> "expected <" + message + "> in\n" + c.errors());
    }

    private static InProcess.Result get(Container app, String path, String... headers) throws Exception {
        var call = InProcess.get(path).header("Accept", "text/html");
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(app.get(Handler.class));
    }

    // ---- classes

    @Test void aClassFilledWithSetters() throws Exception {
        Compile c = compile(true, Map.of("demo", "<h1>{title}</h1>{count}|{open}|{note or 'none'}|{total}<i sm-each=\"x : items\">{x}</i>"),
                "@lombok.Getter @lombok.Setter public abstract class BasePage<T> { private String title; private List<T> items; }",
                "@View(\"demo\") @lombok.Getter @lombok.Setter public class Demo extends BasePage<String> { private int count; private boolean open; private Optional<String> note;"
                        + " public int total() { return count * 2; } }",
                "@Controller public class C {"
                        + " @Get(\"/\") Demo full() { Demo d = new Demo(); d.setTitle(\"<T>\"); d.setItems(List.of(\"a\", \"b\")); d.setCount(2); d.setOpen(true);"
                        + "   d.setNote(Optional.of(\"n\")); return d; }"
                        + " @Get(\"/empty\") Demo empty() { return new Demo(); }"
                        + " @Get(\"/maybe\") Optional<Demo> maybe() { return Optional.empty(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("<h1>&lt;T&gt;</h1>2|true|n|4<i>a</i><i>b</i>", get(app, "/").text());
            assertEquals("<h1></h1>0|false|none|0", get(app, "/empty").text(), "what was not set shows nothing");
            assertEquals(404, get(app, "/maybe").status());
        }
    }

    @Test void aClassWithoutLombok() throws Exception {
        Compile c = compile(false, Map.of("demo", "{a}{b}{c}{size}"),
                "@View(\"demo\") public class Demo { public String a = \"1\"; String b = \"2\"; private String c = \"3\"; private static String size = \"\";"
                        + " public String getC() { return c; } public int size() { return 4; } public int getSize() { return 5; }"
                        + " public String boom() { throw new IllegalStateException(\"the page does not show it\"); } }",
                "@Controller public class C { @Get(\"/\") Demo demo() { return new Demo(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals("1234", get(app, "/").text());
        }
    }

    @Test void mistakesWithClassesAreExplained() throws Exception {
        rejected("{a}", "Demo.a needs a getter", "@View(\"demo\") public class Demo { private String a; }");
        rejected("{a}", "Base.a needs a getter", "public class Base { private String a; }", "@View(\"demo\") public class Demo extends Base { }");
        rejected("{b}", "unknown name b; known here: a", "@View(\"demo\") public class Demo { public String a; }");
        rejected("{hashCode}", "unknown name hashCode", "@View(\"demo\") public class Demo { @Override public int hashCode() { return 1; } @Override public boolean equals(Object o) { return o == this; } }");
        rejected("{a}", "use Optional<Integer>", "@View(\"demo\") public record Demo(OptionalInt a) { }");
        for (String type : new String[] {"abstract class Demo", "class Demo<T>", "record Demo<T>(T x)", "interface Demo", "enum Demo"}) {
            rejected("x", "@View goes on a class or a record", "@View(\"demo\") public " + type + " { }");
        }
    }

    // ---- once

    private static final String[] NOTES = {
            "@View(\"demo\") public class Demo { public String always = \"stays\"; }",
            "@Controller public class C {"
                    + " @Get(\"/\") Demo demo() { return new Demo(); }"
                    + " @Get(\"/plain\") String plain() { return \"\"; }"
                    + " @Get(\"/on\") Redirect on() { return new Redirect(\"/\"); }"
                    + " @Post(\"/save\") Redirect save(String text, Response response) { SetCookie.of(\"other\", \"x\").addTo(response); return new Redirect(\"/\").once(\"saved\", text).once(\"kind\", \"good\"); }"
                    + " @Post(\"/thrown\") void thrown() { throw new Redirect(\"/\").once(\"saved\", \"thrown\"); } }"};
    private static final Map<String, String> TEMPLATE = Map.of("demo", "<sm-box>{always}</sm-box><i id=\"part\" sm-fragment>part</i>",
            "components/box", "<p sm-if=\"once('saved')\" class=\"{once('kind')}\">{once('saved')}</p><slot/>");
    private static final String AFTER = "stays<i id=\"part\">part</i>";

    private static String cookie(InProcess.Result answer, String name) {
        List<String> all = answer.headers().all("Set-Cookie").stream().filter(c -> c.startsWith(name + "=")).toList();
        assertEquals(1, all.size(), () -> answer.headers().all("Set-Cookie").toString());
        return all.getFirst();
    }

    private static InProcess.Result save(Container app, String text, String... headers) throws Exception {
        var call = InProcess.post("/save?text=" + java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8));
        for (int i = 0; i < headers.length; i += 2) call.header(headers[i], headers[i + 1]);
        return call.send(app.get(Handler.class));
    }

    @Test void aTextForTheNextPageIsGoneAfterIt() throws Exception {
        Compile c = compile(false, TEMPLATE, NOTES).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            for (String text : List.of("Saved", "<script>alert(1)</script>", "a=b&c; d,\"é漢😀\r\nSet-Cookie: x=1")) {
                var answer = save(app, text);
                assertEquals(303, answer.status());
                assertTrue(cookie(answer, "other").startsWith("other=x;"), "the cookies of the route stay");
                String sent = cookie(answer, "once");
                assertTrue(sent.contains("; Max-Age=60") && sent.contains("; HttpOnly") && sent.contains("; SameSite=Lax") && !sent.contains("Secure"), sent);
                String back = sent.substring(0, sent.indexOf(';'));

                var part = get(app, "/", "Cookie", back, "HX-Request", "true", "HX-Target", "div#part");
                assertEquals("<i id=\"part\">part</i>", part.text());
                assertNull(part.header("Set-Cookie"), "nobody has seen it yet");
                assertNull(get(app, "/plain", "Cookie", back).header("Set-Cookie"));
                assertNull(get(app, "/on", "Cookie", back).header("Set-Cookie"), "one redirect may lead to another");

                var page = get(app, "/", "Cookie", "a=b; " + back);
                String escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
                assertEquals("<p class=\"good\">" + escaped + "</p>" + AFTER, page.text());
                assertTrue(cookie(page, "once").startsWith("once=; Path=/; Max-Age=0"), "the browser forgets it");
                assertEquals("no-store", page.header("Cache-Control"));
            }
            var after = get(app, "/");
            assertEquals(AFTER, after.text());
            assertNull(after.header("Set-Cookie"));
            assertNull(after.header("Cache-Control"));
        }
    }

    @Test void aThrownRedirectAndAScriptBringItToo() throws Exception {
        Compile c = compile(false, TEMPLATE, NOTES).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            String thrown = cookie(InProcess.post("/thrown").send(app.get(Handler.class)), "once");
            assertTrue(get(app, "/", "Cookie", thrown.substring(0, thrown.indexOf(';'))).text().contains(">thrown</p>"));
            var script = save(app, "x", "HX-Request", "true");
            assertEquals(204, script.status());
            assertEquals("/", script.header("HX-Redirect"));
            assertTrue(cookie(script, "once").length() > 30);
        }
    }

    @Test void overHttpsNoOtherHostCanSetIt() throws Exception {
        Compile c = compile(false, TEMPLATE, NOTES).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("web.forwarded.trusted", "10.0.0.1").start()) {
            var peer = new java.net.InetSocketAddress("10.0.0.1", 5);
            var answer = InProcess.post("/save?text=x").from(peer).header("X-Forwarded-Proto", "https").send(app.get(Handler.class));
            String sent = cookie(answer, "__Host-once");
            assertTrue(sent.contains("; Secure"), sent);
            String value = sent.substring(sent.indexOf('=') + 1, sent.indexOf(';'));
            for (String name : new String[] {"once", "__Host-once"}) {
                String page = InProcess.get("/").from(peer).header("X-Forwarded-Proto", "https").header("Cookie", name + "=" + value).send(app.get(Handler.class)).text();
                assertEquals(name.startsWith("__"), page.contains("<p"), page);
            }
        }
    }

    @Test void whatABrowserMakesUpHarmsNothing() throws Exception {
        Compile c = compile(false, TEMPLATE, NOTES).expectSuccess();
        String saved = Base64.getUrlEncoder().withoutPadding().encodeToString("saved".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (Container app = c.app("t.MainWiring").start()) {
            for (String made : List.of("", "=", "&", "&&=&", "%%%", saved, "=" + saved, saved + "=!!", saved + "=A", "x".repeat(3000), saved + "==")) {
                var page = get(app, "/", "Cookie", "once=" + made);
                assertEquals(200, page.status(), made);
                assertEquals(AFTER, page.text(), made);
            }
        }
    }

    @Test void itIsShortAndNeverMarkup() throws Exception {
        Compile c = compile(false, TEMPLATE, NOTES).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            assertEquals(303, save(app, "x".repeat(2500)).status());
            var tooLong = save(app, "x".repeat(4000));
            assertEquals(500, tooLong.status());
            assertTrue(tooLong.headers().all("Set-Cookie").stream().noneMatch(s -> s.startsWith("once")), "nothing half sent");
        }
        String view = "@View(\"demo\") public class Demo { }";
        rejected("{raw(once('saved'))}", "comes from the browser", view);
        rejected("{once()}", "once('saved')", view);
        rejected("{once(3)}", "once('saved')", view);
    }
}
