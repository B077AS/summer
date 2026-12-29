package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The password changes while a login with the old one is between "that was right" and "here is your session". */
class PasswordRaceTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; ";

    /**
     * Stands still in LoginAttempts.succeeded, which comes right after the password was found to be right. "change" is what
     * a password reset does. rehashed is the plain save that applications write.
     */
    private static final String STORE = "@Component public class Accounts implements UserStore, LoginAttempts, Supplier<String>, Consumer<String> {"
            + " record Account(String id, String passwordHash) implements User { }"
            + " private final Map<String, Account> all = new ConcurrentHashMap<>(); private final Provider<Users> users;"
            + " private volatile CountDownLatch reached; private volatile CountDownLatch go;"
            + " public Accounts(Provider<Users> users) { this.users = users;"
            + "   all.put(\"ann\", new Account(\"ann\", Passwords.hash(\"secret\"))); all.put(\"bob\", new Account(\"bob\", Passwords.bcrypt(\"secret\"))); }"
            + " public Optional<Account> byId(String id) { return Optional.ofNullable(all.get(id)); }"
            + " public Optional<Account> byLogin(String login) { return byId(login); }"
            + " public void rehashed(User user, String hash) { all.put(user.id(), new Account(user.id(), hash)); }"
            + " public long attempt(String login, String address, String device) { return 0; }"
            + " public void succeeded(String login, String address, String device) { if (go == null) return; reached.countDown();"
            + "   try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); } }"
            + " public void accept(String what) { if (what.equals(\"hold\")) { reached = new CountDownLatch(1); go = new CountDownLatch(1); return; }"
            + "   if (what.equals(\"go\")) { var g = go; go = null; g.countDown(); return; }"
            + "   all.put(what, new Account(what, Passwords.hash(\"new password\"))); users.get().logoutAll(what); }"
            + " public String get() { try { return String.valueOf(reached.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { return \"interrupted\"; } } }";

    private static InProcess.Result post(Handler h, String path, String user, String password) {
        return InProcess.post(path).header("Content-Type", "application/x-www-form-urlencoded")
                .body("login=" + user + "&password=" + password).send(h);
    }

    @SuppressWarnings("unchecked")
    @Test void aLoginInFlightDoesNotOutliveAChangedPassword() throws Exception {
        Compile c = new Compile(dir).sources("t",
                "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS + "@App @Use({FormLogin.class, TokenLogin.class}) public class Main { }",
                "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS + STORE,
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.id(); } }").expectSuccess();
        for (String user : new String[]{"ann", "bob"}) {                       // bob's bcrypt hash is replaced at login
            for (String path : new String[]{"/login", "/token"}) {
                try (Container app = c.app("t.MainWiring").property("security.jwt.secret", "0123456789abcdef0123456789abcdef").start()) {
                    Handler h = app.get(Handler.class);
                    Object accounts = app.get(c.type("t.Accounts"));
                    ((Consumer<String>) accounts).accept("hold");
                    var late = CompletableFuture.supplyAsync(() -> post(h, path, user, "secret"));
                    assertEquals("true", ((Supplier<String>) accounts).get());
                    ((Consumer<String>) accounts).accept(user);
                    ((Consumer<String>) accounts).accept("go");
                    var answer = late.get(10, TimeUnit.SECONDS);
                    assertEquals(401, answer.status(), user + " " + path + " " + answer.text());
                    String cookie = answer.header("Set-Cookie");
                    if (cookie != null) assertEquals(401, InProcess.get("/me").header("Cookie", cookie.split(";")[0]).send(h).status());
                    assertEquals(401, post(h, "/login", user, "secret").status(), user + ": the old password is back");
                    assertEquals(204, post(h, "/login", user, "new password").status(), user + ": the new password is gone");
                }
            }
        }
    }

    /** Stands still between "has no second factor" and the answer, while one is set up, which ends every other login. */
    @SuppressWarnings("unchecked")
    @Test void aLoginInFlightDoesNotOutliveANewSecondFactor() throws Exception {
        String factors = "@Component public class Factors implements SecondFactorStore, Supplier<String>, Consumer<String> {"
                + " private final Map<String, Factor> all = new ConcurrentHashMap<>(); private final Provider<Users> users;"
                + " private volatile CountDownLatch reached; private volatile CountDownLatch go;"
                + " public Factors(Provider<Users> users) { this.users = users; }"
                + " public Optional<Factor> get(String id) { var found = Optional.ofNullable(all.get(id)); var g = go; if (g == null) return found; go = null;"
                + "   reached.countDown(); try { g.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); } return found; }"
                + " public void put(String id, Factor f) { all.put(id, f); } public void remove(String id) { all.remove(id); }"
                + " public boolean use(String id, long step) { return true; } public boolean spend(String id, String hash) { return false; }"
                + " private CountDownLatch held; public void accept(String what) { if (what.equals(\"hold\")) { reached = new CountDownLatch(1); go = held = new CountDownLatch(1); return; }"
                + "   put(\"ann\", new Factor(\"x\", true, 1, Set.of())); users.get().logoutAll(\"ann\"); held.countDown(); }"
                + " public String get() { try { return String.valueOf(reached.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { return \"interrupted\"; } } }";
        String more = "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS;
        Compile c = new Compile(dir).sources("t", more + "@App @Use({FormLogin.class, TokenLogin.class, Totp.class}) public class Main { }",
                more + STORE, more + factors).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("security.totp.key", java.util.Base64.getEncoder().encodeToString(new byte[32])).start()) {
            Handler h = app.get(Handler.class);
            Object store = app.get(c.type("t.Factors"));
            ((Consumer<String>) store).accept("hold");
            var late = CompletableFuture.supplyAsync(() -> post(h, "/token", "ann", "secret"));
            assertEquals("true", ((Supplier<String>) store).get());
            ((Consumer<String>) store).accept("enrol");
            var answer = late.get(10, TimeUnit.SECONDS);
            assertEquals(401, answer.status(), answer.text());
        }
    }

    /** The login stands still after it was told "no second factor", while one is set up, which ends every other login. */
    @SuppressWarnings("unchecked")
    @Test void aSessionInFlightDoesNotOutliveANewSecondFactor() throws Exception {
        String factors = "@Component public class Factors implements SecondFactorStore, Supplier<String>, Consumer<String> {"
                + " private final Map<String, Factor> all = new ConcurrentHashMap<>(); private final Provider<Users> users;"
                + " private final CountDownLatch reached = new CountDownLatch(1); private final CountDownLatch go = new CountDownLatch(1);"
                + " private final java.util.concurrent.atomic.AtomicBoolean asked = new java.util.concurrent.atomic.AtomicBoolean();"
                + " public Factors(Provider<Users> users) { this.users = users; }"
                + " public Optional<Factor> get(String id) { var found = Optional.ofNullable(all.get(id)); if (asked.getAndSet(true)) return found;"
                + "   reached.countDown(); try { go.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); } return found; }"
                + " public void put(String id, Factor f) { all.put(id, f); } public void remove(String id) { all.remove(id); }"
                + " public boolean use(String id, long step) { return true; } public boolean spend(String id, String hash) { return false; }"
                + " public void accept(String who) { put(who, new Factor(\"x\", true, 1, Set.of())); users.get().logoutAll(who); go.countDown(); }"
                + " public String get() { try { return String.valueOf(reached.await(10, TimeUnit.SECONDS)); } catch (InterruptedException e) { return \"interrupted\"; } } }";
        String more = "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS;
        Compile c = new Compile(dir).sources("t", more + "@App @Use({FormLogin.class, Totp.class}) public class Main { }", more + STORE, more + factors,
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.id(); } }").expectSuccess();
        for (String required : new String[]{"false", "true"}) {        // true: the late one is a session to enrol with
            try (Container app = c.app("t.MainWiring").property("security.totp.required", required)
                    .property("security.totp.key", java.util.Base64.getEncoder().encodeToString(new byte[32])).start()) {
                Handler h = app.get(Handler.class);
                Object store = app.get(c.type("t.Factors"));
                var late = CompletableFuture.supplyAsync(() -> post(h, "/login", "ann", "secret"));
                assertEquals("true", ((Supplier<String>) store).get());
                ((Consumer<String>) store).accept("ann");
                var answer = late.get(10, TimeUnit.SECONDS);
                assertEquals(401, answer.status(), required + " " + answer.text());
                assertEquals(null, answer.header("Set-Cookie"));
                assertEquals(202, post(h, "/login", "ann", "secret").status(), "now a code is asked for");
                assertEquals(204, post(h, "/login", "bob", "secret").status(), "and of nobody else");
            }
        }
    }

    private static final String DATA = "import io.github.b077as.summer.data.*; import java.util.function.*; " + IMPORTS;

    private static Object me(Handler h, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(h).text(); }

    /** Until it commits, a transaction that changes a user shows everybody else the old one. */
    @SuppressWarnings("unchecked")
    @Test void whatHappensWhileTheChangeIsNotCommittedDoesNotOutliveIt() throws Exception {
        Compile c = new Compile(dir).sources("t",
                DATA + "@App @Use({Database.class, FormLogin.class}) public class Main { }",
                DATA + "@Component public class Accounts implements UserStore { public record Account(String id, String passwordHash, Set<String> roles) implements User { }"
                        + " private final Db db; public Accounts(Db db) { this.db = db; }"
                        + " @PostInit public void fill() { db.sql(\"create table who (id varchar(9) primary key, hash varchar(200), role varchar(9))\").update();"
                        + "   db.sql(\"insert into who values ('ann', :h, 'plain')\").bind(\"h\", Passwords.hash(\"secret\")).update(); }"
                        + " public Optional<Account> byId(String id) { return db.sql(\"select id, hash, role from who where id = :id\").bind(\"id\", id)"
                        + "   .list(r -> new Account(r.text(1), r.text(2), Set.of(r.text(3)))).stream().findFirst(); }"
                        + " public Optional<Account> byLogin(String login) { return byId(login); } }",
                DATA + "@Component public class Changes implements BiConsumer<String, Runnable> { private final Db db; private final Users users; private final Sessions sessions;"
                        + " public Changes(Db db, Users users, Sessions sessions) { this.db = db; this.users = users; this.sessions = sessions; }"
                        + " @Tx public void accept(String what, Runnable meanwhile) {"
                        + "   if (what.equals(\"role\")) { db.sql(\"update who set role = 'admin'\").update(); users.forget(\"ann\"); }"
                        + "   else { db.sql(\"update who set hash = :h\").bind(\"h\", Passwords.hash(what)).update(); users.logoutAll(\"ann\"); }"
                        + "   meanwhile.run(); }"
                        + " @Tx public void others(Runnable meanwhile) { db.sql(\"update who set role = 'own'\").update(); sessions.logoutOthers(); meanwhile.run(); }"
                        + " @Tx public void again() { users.logoutAll(\"ann\"); sessions.start(User.of(\"ann\")); } }",
                DATA + "@Component public class Between implements Consumer<Runnable> { volatile Runnable next = () -> { }; public void accept(Runnable r) { next = r; } }",
                DATA + "@Controller public class Api { private final Changes changes; private final Between between; public Api(Changes c, Between b) { changes = c; between = b; }"
                        + " @Get(\"/me\") String me() { return Auth.user().roles().toString(); }"
                        + " @Post(\"/others\") void others() { changes.others(between.next); } @Post(\"/again\") void again() { changes.again(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("db.url", TestDb.fresh(null)).property("security.users.cache", "1h").start()) {
            Handler h = app.get(Handler.class);
            var changes = (java.util.function.BiConsumer<String, Runnable>) app.get(c.type("t.Changes"));
            String cookie = post(h, "/login", "ann", "secret").header("Set-Cookie").split(";")[0];
            assertEquals("[plain]", me(h, cookie));
            changes.accept("role", () -> assertEquals("[plain]", CompletableFuture.supplyAsync(() -> me(h, cookie)).join()));
            assertEquals("[admin]", me(h, cookie), "the old one was cached");

            String[] late = new String[1];
            Runnable login = () -> late[0] = CompletableFuture.supplyAsync(() -> post(h, "/login", "ann", "secret")).join().header("Set-Cookie").split(";")[0];
            changes.accept("new password", login);
            assertEquals(401, post(h, "/login", "ann", "secret").status());
            assertEquals(401, InProcess.get("/me").header("Cookie", late[0]).send(h).status(), "a session of the old password");

            // the session that the change itself starts stays
            changes.accept("secret", () -> { });
            String own = post(h, "/login", "ann", "secret").header("Set-Cookie").split(";")[0];
            ((java.util.function.Consumer<Runnable>) app.get(c.type("t.Between"))).accept(login);
            var others = InProcess.post("/others").header("Cookie", own).send(h);
            String renewed = others.header("Set-Cookie").split(";")[0];
            assertEquals("[own]", me(h, renewed));
            assertEquals(401, InProcess.get("/me").header("Cookie", own).send(h).status());
            assertEquals(401, InProcess.get("/me").header("Cookie", late[0]).send(h).status());
            String again = InProcess.post("/again").header("Cookie", renewed).send(h).header("Set-Cookie").split(";")[0];
            assertEquals("[own]", me(h, again));
            assertEquals(401, InProcess.get("/me").header("Cookie", renewed).send(h).status());
        }
    }

    /** The same for tokens: a login with the old password, before the commit, holds a refresh token that lasts for weeks. */
    @SuppressWarnings("unchecked")
    @Test void aRefreshTokenOfTheOldPasswordDoesNotOutliveTheCommit() throws Exception {
        for (String stores : new String[] {"memory", "database"}) {
            Compile c = new Compile(dir.resolve("r" + stores.length())).sources("t",
                    DATA + "@App @Use({Database.class, TokenLogin.class}) public class Main { }",
                    DATA + "@Component public class Accounts implements UserStore { public record Account(String id, String passwordHash) implements User { }"
                            + " private final Db db; public Accounts(Db db) { this.db = db; }"
                            + " @PostInit public void fill() { db.sql(\"create table who (id varchar(9) primary key, hash varchar(200))\").update();"
                            + "   db.sql(\"insert into who values ('ann', :h)\").bind(\"h\", Passwords.hash(\"secret\")).update(); }"
                            + " public Optional<Account> byId(String id) { return db.sql(\"select id, hash from who where id = :id\").bind(\"id\", id)"
                            + "   .list(r -> new Account(r.text(1), r.text(2))).stream().findFirst(); }"
                            + " public Optional<Account> byLogin(String login) { return byId(login); } }",
                    DATA + "@Component public class Changes implements Function<Runnable, String> { private final Db db; private final Users users; private final Tokens tokens;"
                            + " public Changes(Db db, Users users, Tokens tokens) { this.db = db; this.users = users; this.tokens = tokens; }"
                            + " @Tx public String apply(Runnable meanwhile) { db.sql(\"update who set hash = :h\").bind(\"h\", Passwords.hash(\"new password\")).update();"
                            + "   users.logoutAll(\"ann\"); String own = tokens.issue(User.of(\"ann\")).refreshToken(); meanwhile.run(); return own; } }").expectSuccess();
            try (Container app = c.app("t.MainWiring").property("db.url", TestDb.fresh(null)).property("security.store", stores).property("security.jwt.secret", "0123456789abcdef0123456789abcdef").start()) {
                Handler h = app.get(Handler.class);
                var tokens = app.get(io.github.b077as.summer.security.Tokens.class);
                var changes = (java.util.function.Function<Runnable, String>) app.get(c.type("t.Changes"));
                String[] late = new String[1];
                String own = changes.apply(() -> {
                    var answer = CompletableFuture.supplyAsync(() -> post(h, "/token", "ann", "secret")).join();
                    assertEquals(200, answer.status(), answer.text());
                    var found = java.util.regex.Pattern.compile("\"refresh_?[tT]oken\"\\s*:\\s*\"([^\"]+)\"").matcher(answer.text());
                    assertTrue(found.find(), answer.text());
                    late[0] = found.group(1);
                });
                assertThrows(io.github.b077as.summer.web.Unauthorized.class, () -> tokens.refresh(late[0]), "a token of the old password");
                assertEquals("Bearer", tokens.refresh(own).tokenType(), "the one that the change itself issued stays");
            }
        }
    }

    /** Two logins move an account to a new hash at once: neither is refused for the other's. */
    @Test void rehashingTwiceAtOnceRefusesNobody() throws Exception {
        Compile c = new Compile(dir).sources("t",
                "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS + "@App @Use(FormLogin.class) public class Main { }",
                "import java.util.concurrent.*; import java.util.function.*; " + IMPORTS + STORE).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            var logins = new CompletableFuture<?>[6];
            for (int i = 0; i < logins.length; i++) {
                logins[i] = CompletableFuture.runAsync(() -> assertEquals(204, post(h, "/login", "bob", "secret").status()));
            }
            CompletableFuture.allOf(logins).get(30, TimeUnit.SECONDS);
        }
    }
}
