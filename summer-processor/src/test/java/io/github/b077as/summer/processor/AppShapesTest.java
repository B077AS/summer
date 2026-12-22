package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.security.ApiKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The security of two real applications, said in Summer. */
class AppShapesTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; ";

    private static final String STORE = "@Component public class Accounts implements UserStore {"
            + " record Account(String id, String passwordHash) implements User { }"
            + " private final Account ann = new Account(\"ann\", Passwords.hash(\"correct horse battery\"));"
            + " public Optional<Account> byId(String id) { return id.equals(\"ann\") ? Optional.of(ann) : Optional.empty(); }"
            + " public Optional<Account> byLogin(String login) { return byId(login); } }";

    private Compile compile(String use, String... sources) throws Exception {
        String[] all = new String[sources.length + 1];
        all[0] = IMPORTS + "@App @Use(" + use + ") public class Main { }";
        for (int i = 0; i < sources.length; i++) all[i + 1] = IMPORTS + sources[i];
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all).expectSuccess();
    }

    private static final String FORM = "application/x-www-form-urlencoded";

    /**
     * Four areas with four sets of rules: open API documentation, a service API for API keys only, a dashboard for
     * logged-in browsers only, and a public website with a few private pages.
     */
    @Test void fourAreasWithTheirOwnRules() throws Exception {
        ApiKeys.Key key = ApiKeys.generate();
        Compile c = compile("{FormLogin.class, ApiKeys.class}", STORE,
                "@Component public class Keys implements ApiKeyStore { private final String hash;"
                        + " public Keys(@Config(\"test.hash\") String hash) { this.hash = hash; }"
                        + " public Optional<User> byKeyHash(String h) { return h.equals(hash) ? Optional.of(User.of(\"ann\", \"service\")) : Optional.empty(); } }",
                "@Component public class Areas implements SecurityRules { public void rules(Rules r) {"
                        + " r.open(\"/swagger-ui/**\", \"/v3/api-docs/**\");"
                        + " r.group(\"/api/service/**\").role(\"service\").by(ApiKeys.class);"
                        + " r.group(\"/api/**\").by(Sessions.class);"
                        + " r.group(\"/dashboard/**\").by(Sessions.class);"
                        + " r.group(\"/keys/**\").by(Sessions.class);"
                        + " r.open(\"/\", \"/products\", \"/register\", \"/css/**\"); } }",
                "@Controller public class Pages {"
                        + " @Get(\"/\") String home() { return \"home\"; }"
                        + " @Get(\"/v3/api-docs\") String docs() { return \"docs\"; }"
                        + " @Get(\"/api/service/check\") String service() { return \"service\"; }"
                        + " @Get(\"/api/user/me\") String me() { return \"me\"; }"
                        + " @Get(\"/dashboard\") String dashboard() { return \"dashboard\"; } }");
        try (Container app = c.app("t.MainWiring").property("test.hash", key.hash()).property("security.login.attempts", "8").start()) {
            Handler h = app.get(Handler.class);
            var login = InProcess.post("/login").header("Content-Type", FORM).body("login=ann&password=correct+horse+battery").send(h);
            String cookie = login.header("Set-Cookie").split(";")[0];
            record Row(String path, int stranger, int session, int apiKey) { }
            for (Row row : List.of(new Row("/", 200, 200, 200), new Row("/v3/api-docs", 200, 200, 200),
                    new Row("/api/service/check", 401, 403, 200), new Row("/api/user/me", 401, 200, 403),
                    new Row("/dashboard", 401, 200, 403))) {
                assertEquals(row.stranger, InProcess.get(row.path).send(h).status(), row.path + " stranger");
                assertEquals(row.session, InProcess.get(row.path).header("Cookie", cookie).send(h).status(), row.path + " session");
                assertEquals(row.apiKey, InProcess.get(row.path).header("X-API-Key", key.key()).send(h).status(), row.path + " key");
            }
            var away = InProcess.get("/dashboard").header("Accept", "text/html").send(h);
            assertEquals("/login?next=%2Fdashboard", away.header("Location"));
        }
    }

    /** A public website with one contact form: nothing to log into, no cookie, and no other site may post the form. */
    @Test void aPublicSiteWithAForm() throws Exception {
        Compile c = compile("Security.class",
                "@Controller public class Site { @Get(\"/\") String home() { return \"home\"; }"
                        + " @Post(\"/contact\") String contact(Form form) { return \"sent\"; } }");
        try (Container app = c.app("t.MainWiring").property("security.default", "public").start()) {
            Handler h = app.get(Handler.class);
            var home = InProcess.get("/").send(h);
            assertEquals(200, home.status());
            assertEquals(null, home.header("Set-Cookie"));
            assertEquals("object-src 'none'; base-uri 'none'; frame-ancestors 'none'", home.header("Content-Security-Policy"));
            var here = InProcess.post("/contact").header("Content-Type", FORM).header("Host", "site.example")
                    .header("Origin", "https://site.example").body("m=hi").send(h);
            assertEquals("sent", here.text());
            assertEquals(403, InProcess.post("/contact").header("Content-Type", FORM).header("Host", "site.example")
                    .header("Origin", "https://evil.example").body("m=hi").send(h).status());
        }
    }
}
