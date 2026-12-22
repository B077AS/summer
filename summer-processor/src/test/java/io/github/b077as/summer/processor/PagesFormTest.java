package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** summer-pages forms and messages: errors by field, what the request's language picks, and what fails the build. */
class PagesFormTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.pages.*; ";

    private static final String TEMPLATE = "<p lang=\"{lang()}\" title=\"{msg('hello', form.text('name'))}\">{msg('hello', form.text('name'))}</p>"
            + "<b>{error(form, 'name')}|{error(form, 'age')}|{error(form, 'color')}|{error(form, 'tags')}</b>"
            + "<i>{form.ok()}</i>";

    private Compile compile(String template, String messages, String italian) throws IOException {
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime())));
        c.resource("templates/page.html", template);
        c.resource("messages.properties", messages);
        if (italian != null) c.resource("messages_it.properties", italian);
        return c.sources("t",
                "@App @Use(io.github.b077as.summer.pages.Pages.class) public class Main { }",
                "public enum Color { RED, GREEN }",
                IMPORTS + "public record Entry(@Length(min = 2, max = 40) String name, int age, Color color, List<Integer> tags, "
                        + "boolean agreed, Optional<String> note) { }",
                IMPORTS + "@View(\"page\") public record Page(Input<Entry> form) { }",
                IMPORTS + """
                @Controller("/p") public class Forms {
                    @Post public Page post(Input<Entry> form) {
                        if (form.ok()) {
                            Entry e = form.value();
                            if (e.name().equals("taken")) form.reject("name", "taken already");
                            else if (e.name().equals("ann") && !e.toString().equals("Entry[name=ann, age=7, color=RED, tags=[1, 2], agreed=true, note=Optional.empty]")) {
                                throw new AssertionError(e);
                            }
                        }
                        return new Page(form);
                    }
                }
                """);
    }

    private static String post(Handler handler, String language, String... fields) throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) {
            body.append(body.isEmpty() ? "" : "&").append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], StandardCharsets.UTF_8));
        }
        var result = InProcess.request(Method.POST, "/p").header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept-Language", language).body(body.toString().getBytes(StandardCharsets.UTF_8)).send(handler);
        assertEquals(200, result.status());
        return new String(result.body(), StandardCharsets.UTF_8);
    }

    @Test void formsAreReadAndErrorsAreTranslated() throws Exception {
        Compile c = compile(TEMPLATE, "hello=Hello {0}\n", "hello=Ciao {0}\nerror.required=obbligatorio\nerror.min-characters=almeno {0}\n")
                .expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler handler = app.get(Handler.class);
            String good = post(handler, "en", "name", "ann", "age", "7", "color", "RED", "tags", "1", "tags", "2", "agreed", "on", "note", " ");
            assertTrue(good.contains("<b>|||</b><i>true</i>"), good);

            String bad = post(handler, "de, it-CH;q=0.8", "name", "a", "color", "BLUE", "tags", "x");
            assertEquals("<p lang=\"it-CH\" title=\"Ciao a\">Ciao a</p><b>almeno 2|obbligatorio|invalid value|invalid value</b><i>false</i>", bad);

            String taken = post(handler, "fr", "name", "taken", "age", "7", "color", "RED", "agreed", "on");
            assertTrue(taken.startsWith("<p lang=\"en\"") && taken.contains("<b>taken already|||</b>"), taken);

            // what was typed is data wherever it lands, placeholders included
            String hostile = post(handler, "it", "name", "\"><script>{0}", "age", "7", "color", "RED");
            assertFalse(hostile.contains("<script>"), hostile);
            assertTrue(hostile.contains("title=\"Ciao &quot;&gt;&lt;script&gt;{0}\""), hostile);
        }
    }

    @Test void wrongKeysFailTheBuild() throws Exception {
        Compile missing = compile("<p>{msg('nope')}</p>", "hello=Hello\n", null);
        assertFalse(missing.ok);
        assertTrue(missing.errors().contains("messages.properties has no nope"), missing.errors());

        Compile extra = compile("<p>{msg('hello')}</p>", "hello=Hello\n", "helo=Ciao\n");
        assertFalse(extra.ok);
        assertTrue(extra.errors().contains("messages_it.properties has helo"), extra.errors());
    }
}
