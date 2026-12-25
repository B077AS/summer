package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The second factor on every way a password logs in, and resetting a password without going round it. */
class SecondFactorTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.core.*; ";

    private static final String STORE = "@Component public class Accounts implements UserStore {"
            + " record Account(String id, String passwordHash) implements User { }"
            + " private final Map<String, Account> all = new java.util.concurrent.ConcurrentHashMap<>();"
            + " public Accounts() { all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"old password 1\")));"
            + "                    all.put(\"bob\", new Account(\"bob\", Passwords.hash(\"old password 1\"))); }"
            + " public Optional<Account> byId(String id) { return Optional.ofNullable(all.get(id)); }"
            + " public Optional<Account> byLogin(String login) { return byId(login); }"
            + " public void passwordChanged(User user, String hash) { all.put(user.id(), new Account(user.id(), hash)); } }";

    private static final String API = "@Controller public class Api { private final Totp totp;"
            + " public Api(Totp totp) { this.totp = totp; }"
            + " @Get(\"/me\") String me() { return Auth.id(); }"
            + " @Post(\"/2fa/setup\") String setup(Form f) { return totp.begin(f.field(\"password\").orElse(\"\")).secret(); }"
            + " @Post(\"/2fa/confirm\") String confirm(Form f) { return String.join(\",\", totp.confirm(f.field(\"code\").orElse(\"\"))); }"
            + " @Post(\"/2fa/off\") String off(Form f) { totp.disable(f.field(\"password\").orElse(\"\"), f.field(\"code\").orElse(\"\")); return \"off\"; } }";

    private static final String MAIL = "@Component public class Mail implements ResetMessages, java.util.function.Supplier<String> {"
            + " private final java.util.concurrent.LinkedBlockingQueue<String> sent = new java.util.concurrent.LinkedBlockingQueue<>();"
            + " public void send(User user, String token) { sent.add(user.id() + \" \" + token); }"
            + " public String get() { try { return String.valueOf(sent.poll(5, java.util.concurrent.TimeUnit.SECONDS)); }"
            + " catch (InterruptedException e) { throw new IllegalStateException(e); } } }";

    private static final String DATABASE = "@Module public class Database {"
            + " @Provide javax.sql.DataSource source(@Config(\"db.url\") String url) {"
            + " return io.github.b077as.summer.processor.TestDb.at(url); } }";

    private Compile compiled;

    private Container start(String... properties) throws Exception {
        if (compiled == null) {
            compiled = new Compile(dir.resolve("app")).sources("t",
                    IMPORTS + "@App @Use({FormLogin.class, TokenLogin.class, BasicAuth.class, Totp.class, PasswordReset.class,"
                            + " Database.class}) public class Main { }",
                    IMPORTS + STORE, IMPORTS + API, IMPORTS + MAIL, IMPORTS + DATABASE).expectSuccess();
        }
        var app = compiled.app("t.MainWiring").property("db.url", TestDb.fresh()).property("security.store", "database")
                .property("security.totp.key", Base64.getEncoder().encodeToString(new byte[32]));
        for (int i = 0; i < properties.length; i += 2) app.property(properties[i], properties[i + 1]);
        return app.start();
    }

    // ------------------------------------------------------------------ helpers

    private static InProcess.Result post(Handler h, String path, String cookie, String... fields) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < fields.length; i += 2) {
            body.append(i == 0 ? "" : "&").append(fields[i]).append('=').append(URLEncoder.encode(fields[i + 1], StandardCharsets.UTF_8));
        }
        InProcess.Call call = InProcess.post(path).header("Content-Type", "application/x-www-form-urlencoded").body(body.toString());
        if (cookie != null) call.header("Cookie", cookie);
        return call.send(h);
    }

    private static String cookie(InProcess.Result result, String name) {
        for (String set : result.headers().all("Set-Cookie")) {
            if (set.startsWith(name + "=")) return set.split(";")[0];
        }
        throw new AssertionError("no " + name + " cookie: " + result.status() + " " + result.text() + " " + result.headers());
    }

    private static InProcess.Result password(Handler h, String user, String password) {
        return post(h, "/login", null, "login", user, "password", password);
    }

    private static int me(Handler h, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(h).status(); }

    private static InProcess.Result basic(Handler h, String user, String password) {
        String pair = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return InProcess.get("/me").header("Authorization", "Basic " + pair).send(h);
    }

    /** As an authenticator app computes it. */
    private static String code(String secret, int stepsFromNow) throws Exception {
        ByteBuffer bytes = ByteBuffer.allocate(20);
        int held = 0;
        int bits = 0;
        for (char c : secret.toCharArray()) {
            held = held << 5 | "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".indexOf(c);
            bits += 5;
            if (bits >= 8) {
                bits -= 8;
                bytes.put((byte) (held >> bits));
            }
        }
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(bytes.array(), "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(System.currentTimeMillis() / 30_000 + stepsFromNow).array());
        int number = (ByteBuffer.wrap(hash, hash[19] & 0xf, 4).getInt() & 0x7fffffff) % 1_000_000;
        return "%06d".formatted(number);
    }

    private record Enrolled(String secret, List<String> recovery, String session) { }

    private static Enrolled enrol(Handler h, String session) throws Exception {
        var setup = post(h, "/2fa/setup", session, "password", "old password 1");
        assertEquals(200, setup.status(), setup.text());
        String secret = setup.text();
        var confirm = post(h, "/2fa/confirm", session, "code", code(secret, -1));
        assertEquals(200, confirm.status(), confirm.text());
        List<String> recovery = List.of(confirm.text().split(","));
        assertEquals(10, recovery.size());
        return new Enrolled(secret, recovery, cookie(confirm, "__Host-session"));
    }

    // ------------------------------------------------------------------ the second factor

    @Test void aPasswordAloneNoLongerLogsIn() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            String first = cookie(password(h, "ann", "old password 1"), "__Host-session");
            String other = cookie(password(h, "ann", "old password 1"), "__Host-session");
            assertEquals(200, basic(h, "ann", "old password 1").status(), "and Basic remembers it");
            assertEquals(401, post(h, "/2fa/setup", first, "password", "not it").status());
            Enrolled ann = enrol(h, first);
            assertEquals(401, me(h, first), "enrolling gives a new cookie");
            assertEquals(401, me(h, other), "and ends the other sessions");
            assertEquals(200, me(h, ann.session));

            var half = password(h, "ann", "old password 1");
            assertEquals(202, half.status(), half.text());
            assertTrue(half.headers().all("Set-Cookie").stream().noneMatch(c -> c.startsWith("__Host-session=")));
            String pending = cookie(half, "__Host-login");
            assertEquals(401, me(h, pending));
            assertEquals(401, me(h, pending.replace("__Host-login", "__Host-session")));
            assertEquals(401, post(h, "/login/code", null, "code", code(ann.secret, 0)).status(), "no password, no code");
            String forged = pending.substring(0, pending.length() - 2) + (pending.endsWith("AA") ? "BB" : "AA");
            assertEquals(401, post(h, "/login/code", forged, "code", code(ann.secret, 0)).status());
            assertEquals(401, post(h, "/login/code", pending, "code", code(ann.secret, -1)).status(), "used to confirm");
            assertEquals(401, post(h, "/login/code", pending, "code", code(ann.secret, 5)).status(), "another time");
            String now = code(ann.secret, 0);
            var in = post(h, "/login/code", pending, "code", now);
            assertEquals(204, in.status(), in.text());
            assertEquals(200, me(h, cookie(in, "__Host-session")));
            assertEquals(401, post(h, "/login/code", pending, "code", now).status(), "a code works once");

            var refused = basic(h, "ann", "old password 1");
            assertEquals(401, refused.status(), "Basic, remembered or not");
            assertEquals(basic(h, "ann", "wrong").text(), refused.text());
            assertEquals(200, basic(h, "bob", "old password 1").status(), "who has no second factor is as before");

            assertEquals(401, post(h, "/token", null, "login", "ann", "password", "old password 1").status());
            assertEquals(401, post(h, "/token", null, "login", "ann", "password", "old password 1", "code", "000000000").status());
            var token = post(h, "/token", null, "login", "ann", "password", "old password 1", "code", ann.recovery.get(0));
            assertEquals(200, token.status(), token.text());
        }
    }

    /** Two clicks: each used to be shown recovery codes, and those of one were not kept, or it failed. */
    @Test void confirmingTwiceAtOnceShowsOneSetOfRecoveryCodes() throws Exception {
        for (int round = 0; round < 5; round++) {
            try (Container app = start()) {
                Handler h = app.get(Handler.class);
                String session = cookie(password(h, "ann", "old password 1"), "__Host-session");
                String secret = post(h, "/2fa/setup", session, "password", "old password 1").text();
                String code = code(secret, 0);
                var shown = new ArrayList<InProcess.Result>();
                try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                    var all = new ArrayList<java.util.concurrent.Future<InProcess.Result>>();
                    for (int i = 0; i < 4; i++) all.add(threads.submit(() -> post(h, "/2fa/confirm", session, "code", code)));
                    for (var f : all) shown.add(f.get());
                }
                var statuses = shown.stream().map(InProcess.Result::status).toList();
                assertEquals(1, statuses.stream().filter(s -> s == 200).count(), statuses.toString());
                assertTrue(statuses.stream().noneMatch(s -> s >= 500), statuses.toString());
                String recovery = shown.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().text().split(",")[0];
                assertEquals(200, post(h, "/token", null, "login", "ann", "password", "old password 1", "code", recovery).status());
            }
        }
    }

    @Test void aRecoveryCodeWorksOnceAndGuessingStops() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            Enrolled ann = enrol(h, cookie(password(h, "ann", "old password 1"), "__Host-session"));
            String pending = cookie(password(h, "ann", "old password 1"), "__Host-login");
            List<Integer> statuses = new ArrayList<>();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var all = new ArrayList<java.util.concurrent.Future<Integer>>();
                String one = ann.recovery.get(0).toLowerCase(java.util.Locale.ROOT);
                for (int i = 0; i < 8; i++) all.add(threads.submit(() -> post(h, "/login/code", pending, "code", one).status()));
                for (var f : all) statuses.add(f.get());
            }
            assertEquals(1, statuses.stream().filter(s -> s == 204).count(), statuses.toString());
            // confirming and those eight were nine of the ten tries in a quarter of an hour
            assertEquals(401, post(h, "/login/code", pending, "code", "123").status());
            var blocked = post(h, "/login/code", pending, "code", ann.recovery.get(1));
            assertEquals(429, blocked.status(), blocked.text());
        }
    }

    @Test void itCanBeTurnedOffWithThePasswordAndACode() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            Enrolled ann = enrol(h, cookie(password(h, "ann", "old password 1"), "__Host-session"));
            assertEquals(409, post(h, "/2fa/setup", ann.session, "password", "old password 1").status());
            assertEquals(401, post(h, "/2fa/off", ann.session, "password", "old password 1", "code", "000000").status());
            var off = post(h, "/2fa/off", ann.session, "password", "old password 1", "code", ann.recovery.get(0));
            assertEquals(200, off.status(), off.text());
            assertNotEquals(ann.session, cookie(off, "__Host-session"));
            assertEquals(204, password(h, "ann", "old password 1").status());
        }
    }

    @Test void whenRequiredAUserWithoutOneCanOnlyEnrol() throws Exception {
        try (Container app = start("security.totp.required", "true")) {
            Handler h = app.get(Handler.class);
            String limited = cookie(password(h, "ann", "old password 1"), "__Host-session");
            for (String path : List.of("/me", "/2fa/off", "/2fa/setup/", "/2fa/%73etup", "/2fa/../me")) {
                int status = InProcess.get(path).header("Cookie", limited).send(h).status();
                assertTrue(status >= 400, path + " " + status);
            }
            assertEquals(401, me(h, limited));
            assertEquals(401, post(h, "/token", null, "login", "ann", "password", "old password 1").status());
            assertEquals(401, basic(h, "ann", "old password 1").status());
            Enrolled ann = enrol(h, limited);
            assertEquals(200, me(h, ann.session));
            assertEquals(401, me(h, limited));
        }
    }

    // ------------------------------------------------------------------ resetting the password

    @Test void aResetChangesThePasswordAndKeepsTheSecondFactor() throws Exception {
        try (Container app = start()) {
            Handler h = app.get(Handler.class);
            Enrolled ann = enrol(h, cookie(password(h, "ann", "old password 1"), "__Host-session"));
            String half = cookie(password(h, "ann", "old password 1"), "__Host-login");

            var unknown = post(h, "/password/forgot", null, "login", "eve");
            var known = post(h, "/password/forgot", null, "login", "ann");
            assertEquals(202, known.status(), known.text());
            assertEquals(unknown.status(), known.status());
            assertEquals(unknown.text(), known.text());
            String first = token(app);
            assertEquals(202, post(h, "/password/forgot", null, "login", "ann").status());
            String second = token(app);
            assertEquals(400, reset(h, first, "a brand new passphrase").status(), "asking again cancels");
            assertEquals(400, reset(h, second, "password").status(), "a poor one");
            assertEquals(204, reset(h, second, "a brand new passphrase").status(), "and the token is still good");
            assertEquals(400, reset(h, second, "another new passphrase").status(), "once");

            assertEquals(401, me(h, ann.session), "every session ends");
            assertEquals(401, post(h, "/login/code", half, "code", code(ann.secret, 0)).status(), "half a login too");
            assertEquals(401, password(h, "ann", "old password 1").status());
            assertEquals(202, password(h, "ann", "a brand new passphrase").status(), "the code is still asked for");

            post(h, "/password/forgot", null, "login", "ann");
            assertEquals(429, post(h, "/password/forgot", null, "login", "ann").status());
            for (int i = 0; i < 3; i++) post(h, "/password/forgot", null, "login", "nobody");
            assertEquals(429, post(h, "/password/forgot", null, "login", "nobody").status(), "the same for no account");
        }
    }

    @Test void aResetTokenExpires() throws Exception {
        try (Container app = start("security.reset.lifetime", "100ms")) {
            Handler h = app.get(Handler.class);
            post(h, "/password/forgot", null, "login", "ann");
            String token = token(app);
            Thread.sleep(300);
            assertEquals(400, reset(h, token, "a brand new passphrase").status());
        }
    }

    private String token(Container app) throws Exception {
        String[] sent = String.valueOf(compiled.value(app, "t.Mail")).split(" ");
        assertEquals("ann", sent[0]);
        assertTrue(Pattern.matches("[A-Za-z0-9_-]{43}", sent[1]), sent[1]);
        return sent[1];
    }

    private static InProcess.Result reset(Handler h, String token, String password) {
        return post(h, "/password/reset", null, "token", token, "password", password);
    }
}
