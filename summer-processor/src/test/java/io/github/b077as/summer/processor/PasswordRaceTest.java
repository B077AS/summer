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
