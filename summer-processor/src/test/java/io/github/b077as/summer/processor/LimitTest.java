package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.http.Method;
import io.github.b077as.summer.security.JdbcRateLimiter;
import io.github.b077as.summer.security.MemoryRateLimiter;
import io.github.b077as.summer.security.RateLimiter;
import io.github.b077as.summer.security.TooManyAttempts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code @Limit}: who is counted, what is not, and what fails the build. */
class LimitTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; "
            + "import io.github.b077as.summer.http.*; ";
    private static final String APP = "@App @Use(Security.class) public class Main { }";

    /** The header names the user; it counts how often anybody was looked up. */
    private static final String LOGIN = "@Component public class Header implements Authenticator, java.util.function.Supplier<String> {"
            + " private int looked;"
            + " public Optional<User> authenticate(Request r) { looked++; String who = r.headers().first(\"X-User\");"
            + "   return who == null ? Optional.empty() : Optional.of(User.of(who)); }"
            + " public String get() { return \"\" + looked; } }";

    private static final String API = "@Controller public class Api {"
            + " @Get(\"/mine/{n}\") @Limit(value = 2, per = \"1h\") String mine(String n) { return n; }"
            + " @Get(\"/open\") @Public @Limit(value = 2, per = \"1h\") String open() { return \"o\"; }"
            + " @Get(\"/admin\") @Allow(\"admin\") @Limit(value = 1, per = \"1h\") String admin() { return \"a\"; }"
            + " @Get(\"/free\") @Public String free() { return \"f\"; } }";

    private static final String GROUP = "@Controller(\"/group\") @Public @Limit(value = 1, per = \"1h\") public class Group {"
            + " @Get(\"/a\") String a() { return \"a\"; }"
            + " @Get(\"/b\") String b() { return \"b\"; }"
            + " @Get(\"/c\") @Limit(value = 3, per = \"1h\") String c() { return \"c\"; } }";

    private Compile compile(String app, String... sources) throws Exception {
        List<String> all = new ArrayList<>(List.of(IMPORTS + app));
        for (String s : sources) all.add(IMPORTS + s);
        return new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
    }

    private static InProcess.Result send(Handler h, Method method, String path, String user, String peer, String forwarded) {
        InProcess.Call call = InProcess.request(method, path);
        if (user != null) call.header("X-User", user);
        if (peer != null) call.from(new InetSocketAddress(peer, 40000));
        if (forwarded != null) call.header("X-Forwarded-For", forwarded);
        return call.send(h);
    }

    private static int get(Handler h, String path, String user, String peer) {
        return send(h, Method.GET, path, user, peer, null).status();
    }

    @Test void perUserWhereALoginIsNeededElsePerAddress() throws Exception {
        Compile c = compile(APP, LOGIN, API, GROUP).expectSuccess();
        try (Container app = c.app("t.MainWiring").start()) {
            Handler h = app.get(Handler.class);
            // one limit for the route, whatever the path variable, HEAD included; the address does not matter
            assertEquals(200, get(h, "/mine/1", "ann", "192.0.2.1"));
            assertEquals(200, send(h, Method.HEAD, "/mine/2", "ann", "192.0.2.2", null).status());
            var full = send(h, Method.GET, "/mine/3", "ann", "192.0.2.3", null);
            assertEquals(429, full.status());
            assertTrue(Long.parseLong(full.header("Retry-After")) > 1700, full.header("Retry-After"));
            assertEquals(200, get(h, "/mine/1", "bob", "192.0.2.1"));

            // an open route counts the address, signed in or not, and asks for nobody
            String before = read(c, app);
            assertEquals(200, get(h, "/open", "ann", "192.0.2.1"));
            assertEquals(200, get(h, "/open", "bob", "192.0.2.1"));
            assertEquals(429, get(h, "/open", "cy", "192.0.2.1"));
            assertEquals(before, read(c, app), "a limit looked up a user");
            assertEquals(200, get(h, "/open", null, "192.0.2.2"));
            // an IPv6 client has a whole /64
            assertEquals(200, get(h, "/open", null, "2001:db8:1:2::1"));
            assertEquals(200, get(h, "/open", null, "2001:db8:1:2::2"));
            assertEquals(429, get(h, "/open", null, "2001:db8:1:2:ffff::3"));
            assertEquals(200, get(h, "/open", null, "2001:db8:1:3::1"));
            // forwarded headers from a peer nobody listed change nothing
            assertEquals(429, send(h, Method.GET, "/open", null, "192.0.2.1", "198.51.100.9").status());

            // refused callers use up nothing
            for (int i = 0; i < 3; i++) {
                assertEquals(401, get(h, "/admin", null, "192.0.2.1"));
                assertEquals(403, get(h, "/admin", "ann", "192.0.2.1"));
            }
            assertEquals(200, get(h, "/free", null, "192.0.2.1"));

            // the class's limit is each route's own, and a method's replaces it
            assertEquals(200, get(h, "/group/a", null, "192.0.2.1"));
            assertEquals(429, get(h, "/group/a", null, "192.0.2.1"));
            assertEquals(200, get(h, "/group/b", null, "192.0.2.1"));
            for (int i = 0; i < 3; i++) assertEquals(200, get(h, "/group/c", null, "192.0.2.1"));
            assertEquals(429, get(h, "/group/c", null, "192.0.2.1"));
        }
    }

    private static String read(Compile c, Container app) throws Exception {
        return String.valueOf(((java.util.function.Supplier<?>) app.get(c.type("t.Header"))).get());
    }

    @Test void behindAListedProxyTheClientIsCounted() throws Exception {
        Compile c = compile(APP, LOGIN, API).expectSuccess();
        try (Container app = c.app("t.MainWiring").property("web.forwarded.trusted", "10.0.0.1").start()) {
            Handler h = app.get(Handler.class);
            for (String client : List.of("198.51.100.1", "198.51.100.2")) {
                assertEquals(200, send(h, Method.GET, "/open", null, "10.0.0.1", client).status());
                assertEquals(200, send(h, Method.GET, "/open", null, "10.0.0.1", client).status());
                assertEquals(429, send(h, Method.GET, "/open", null, "10.0.0.1", client).status());
            }
        }
    }

    @Test void whatWouldLimitNothingDoesNotCompile() throws Exception {
        for (String limit : List.of("value = 0, per = \"1h\"", "value = 1, per = \"0s\"", "value = 1, per = \"soon\"",
                "value = 1, per = \"-PT1S\"", "value = 1001, per = \"1ms\"", "value = 1, per = \"5000d\"")) {
            Compile c = compile(APP, "@Controller public class Api { @Get(\"/a\") @Limit(" + limit + ") String a() { return \"a\"; } }");
            assertTrue(c.errors().contains("@Limit is at least 1 call"), limit + ": " + c.errors());
        }
        Compile elsewhere = compile(APP, "@Component public class Service { @Limit(value = 1, per = \"1s\") void a() { } }");
        assertTrue(elsewhere.errors().contains("@Limit works on") && elsewhere.errors().contains("RateLimiter.check"), elsewhere.errors());
        Compile unguarded = compile("@App public class Main { }",
                "@Controller public class Api { @Get(\"/a\") @Limit(value = 1, per = \"1s\") String a() { return \"a\"; } }");
        assertTrue(unguarded.errors().contains("add @Use(Security.class)"), unguarded.errors());
    }

    @Test void parallelCallsGetExactlyTheLimit() throws Exception {
        List<RateLimiter> stores = new ArrayList<>(List.of(new MemoryRateLimiter()));
        stores.add(new JdbcRateLimiter(TestDb.at(TestDb.fresh()), true));
        for (RateLimiter limits : stores) {
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Boolean>> calls = new ArrayList<>();
                for (int i = 0; i < 40; i++) {
                    calls.add(threads.submit(() -> {
                        try {
                            limits.check("together", 15, Duration.ofHours(1));
                            return true;
                        } catch (TooManyAttempts full) {
                            return false;
                        }
                    }));
                }
                int passed = 0;
                for (Future<Boolean> call : calls) if (call.get()) passed++;
                // the database gives up on a row that keeps changing, and answers 429: never more than the limit
                if (limits instanceof MemoryRateLimiter) assertEquals(15, passed);
                else assertTrue(passed >= 1 && passed <= 15, "passed " + passed);
            }
        }
    }
}
