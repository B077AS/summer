package io.github.b077as.summer.processor;

import io.github.b077as.json.Json77;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Random hostile text in every place a value may go: the page keeps its shape, and no URL runs code. */
class PagesFuzzTest {
    @TempDir Path dir;

    private static final String TEMPLATE = """
            <html><head><title>{v}</title></head><body>
            <p title="{v}" data-x='{v}' data-y={v}>{v}</p>
            <a href="{v}">whole</a><a href="/p/{v}?q={v}">parts</a><a href="{v}/tail">base</a>
            <form action="{v}"><input value="{v}" placeholder="a {v} b"><textarea>{v}</textarea></form>
            <img src="{v}" alt="{v}"><svg><a xlink:href="{v}">s</a></svg>
            <!-- {v} -->
            <script>
            // @page
            const v = "sample";
            </script>
            </body></html>""";

    private static final String[] PIECES = {"<", ">", "\"", "'", "&", "=", "/", " ", "\t", "\n", "\r", "\u0000", "\u0001", "\u00a0", "\u2028",
            "`", "{", "}", "(", ")", ";", ":", "\\", "-", "--", "!", "%", "#", "?", ".", "a", "x", "javascript", "JaVaScRiPt:", "data:",
            "</script>", "</textarea>", "</title>", "<script>", "<!--", "-->", "--!>", "onload", "&colon;", "&#106;", "${x}", "\uD83D\uDE00"};

    /** Tag and attribute names in order, read the way a browser splits a start tag. */
    private static List<String> shape(String html) {
        List<String> out = new ArrayList<>();
        int i = 0;
        while ((i = html.indexOf('<', i)) >= 0) {
            if (html.startsWith("<!--", i)) {
                int end = html.indexOf("-->", i + 4);
                assertFalse(html.substring(i + 4, end).contains("--!>"), html);
                i = end + 3;
                out.add("#comment");
                continue;
            }
            int j = i + 1;
            StringBuilder name = new StringBuilder();
            while (j < html.length() && " \t\r\n>".indexOf(html.charAt(j)) < 0) name.append(html.charAt(j++));
            out.add(name.toString());
            while (j < html.length() && html.charAt(j) != '>') {
                if (" \t\r\n".indexOf(html.charAt(j)) >= 0) {
                    j++;
                    continue;
                }
                StringBuilder attribute = new StringBuilder("@");
                while ("= \t\r\n>".indexOf(html.charAt(j)) < 0) attribute.append(html.charAt(j++));
                out.add(attribute.toString());
                if (html.charAt(j) == '=') {
                    char quote = html.charAt(++j);
                    assertTrue(quote == '"' || quote == '\'', "an unquoted value in " + html);
                    j = html.indexOf(quote, j + 1) + 1;
                }
            }
            String tag = name.toString().toLowerCase(Locale.ROOT);
            if (tag.equals("script") || tag.equals("textarea") || tag.equals("title")) {
                int end = html.toLowerCase(Locale.ROOT).indexOf("</" + tag, j);
                i = end;
            } else {
                i = j + 1;
            }
        }
        return out;
    }

    private static final Pattern URL = Pattern.compile("(?:href|src|action)=\"([^\"]*)\"");

    private static String decoded(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
    }

    @Test void nothingAValueSaysChangesThePage() throws Exception {
        Compile c = new Compile(dir.resolve("fuzz"));
        c.resource("templates/demo.html", TEMPLATE);
        c.sources("t", "@App @Use(io.github.b077as.summer.pages.Pages.class) public class Main { }",
                "@io.github.b077as.summer.pages.View(\"demo\") public record Demo(String v) { }").expectSuccess();
        var make = c.type("t.Demo").getDeclaredConstructors()[0];
        make.setAccessible(true);
        var render = c.type("t.Demo_View").getMethod("html", c.type("t.Demo"));
        List<String> expected = shape((String) render.invoke(null, make.newInstance("a")));
        var json = Json77.builder().build();
        Random random = new Random(77);
        for (int round = 0; round < 20_000; round++) {
            StringBuilder value = new StringBuilder();
            for (int n = random.nextInt(8); n >= 0; n--) value.append(PIECES[random.nextInt(PIECES.length)]);
            String v = value.toString();
            String html = (String) render.invoke(null, make.newInstance(v));
            assertEquals(expected, shape(html), () -> "value " + json.write(v) + " in\n" + html);

            var urls = URL.matcher(html);
            while (urls.find()) {
                // what a browser does before it looks for the scheme
                String url = decoded(urls.group(1)).replaceAll("[\\t\\r\\n]", "").replaceAll("^[\\u0000-\\u0020]+", "");
                var scheme = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):").matcher(url);
                if (scheme.find()) {
                    assertTrue(Set.of("http", "https", "mailto", "tel", "about").contains(scheme.group(1).toLowerCase(Locale.ROOT)),
                            () -> "value " + json.write(v) + " gives " + url);
                }
            }
            int from = html.indexOf("const v = ") + "const v = ".length();
            String literal = html.substring(from, html.indexOf(";\n</script>", from));
            assertEquals(v, json.read(literal, String.class), literal);
            assertFalse(literal.contains("<"), literal);
        }
    }

    @Test void anAnimationCannotWriteALink() throws Exception {
        for (String template : List.of("<svg><a><animate attributeName=\"href\" values=\"{v}\"/></a></svg>",
                "<svg><a><set attributeName=\"href\" to=\"{v}\"/></a></svg>", "<svg><a><animate attributeName=\"{v}\" from=\"0\"/></a></svg>",
                "<style>p { color: {v} }</style><p style=\"{v}\">x</p>", "<iframe srcdoc=\"{v}\"></iframe>", "<p ONCLICK=\"{v}\">x</p>")) {
            Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
            c.resource("templates/demo.html", template);
            c.sources("t", "@App @Use(io.github.b077as.summer.pages.Pages.class) public class Main { }",
                    "@io.github.b077as.summer.pages.View(\"demo\") public record Demo(String v) { }");
            assertFalse(c.ok, "accepted: " + template);
            assertTrue(c.errors().contains("could run as code"), c.errors());
        }
    }
}
