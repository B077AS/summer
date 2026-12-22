package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.mail.Mailer;
import io.github.b077as.summer.mail.Sent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Use(Mailer.class)} in an application: a {@code @View} as the body, and the stored outbox. */
class MailTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.mail.*; import io.github.b077as.summer.pages.*; "
            + "import io.github.b077as.summer.scheduler.*; ";

    @Test void aPageIsTheBodyInTheLanguageAskedForAndTheOutboxSendsIt() throws Exception {
        Compile c = new Compile(dir.resolve("app"));
        c.resource("templates/welcome.html", "<p>{msg('hello', name)}</p><a href=\"{link}\">{msg('confirm')}</a>");
        c.resource("messages.properties", "hello=Hello {0}\nconfirm=Confirm");
        c.resource("messages_it.properties", "hello=Ciao {0}\nconfirm=Conferma");
        c.sources("t",
                IMPORTS + "@App @Use({Outbox.class, Scheduler.class, Pages.class}) public class Main { }",
                IMPORTS + "@View(\"welcome\") public record Welcome(String name, String link) { }",
                IMPORTS + """
                @Component public class Signup implements java.util.function.Supplier<String> {
                    private final Outbox outbox;
                    public Signup(Outbox outbox) { this.outbox = outbox; }
                    public String get() {
                        return outbox.send(Mail.to("ann@example.com").subject("Benvenuta").lang(Locale.ITALIAN)
                                .page(new Welcome("<Ann>", "https://example.com/c?a=1&b=2")));
                    }
                }
                """).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("mail.capture", "true").property("mail.from", "app@example.com")
                .property("scheduler.poll", "100ms").start()) {
            @SuppressWarnings("unchecked")
            Supplier<String> signup = (Supplier<String>) app.get(c.type("t.Signup"));
            String id = signup.get();
            Mailer mailer = app.get(Mailer.class);
            for (int i = 0; i < 100 && mailer.sent().isEmpty(); i++) Thread.sleep(50);
            Sent sent = mailer.sent().getFirst();
            assertEquals(id, sent.id());
            assertTrue(sent.raw().contains("Ciao &lt;Ann&gt;"), sent.raw());
            assertTrue(sent.raw().contains("Conferma"), sent.raw());
        }
    }
}
