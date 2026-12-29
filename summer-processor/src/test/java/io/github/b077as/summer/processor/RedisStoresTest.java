package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.redis.Redis;
import io.github.b077as.summer.security.JdbcLoginAttempts;
import io.github.b077as.summer.security.JdbcRateLimiter;
import io.github.b077as.summer.security.JdbcRefreshStore;
import io.github.b077as.summer.security.JdbcResetStore;
import io.github.b077as.summer.security.JdbcSecondFactorStore;
import io.github.b077as.summer.security.JdbcSessionStore;
import io.github.b077as.summer.security.LoginAttempts;
import io.github.b077as.summer.security.MemoryLoginAttempts;
import io.github.b077as.summer.security.MemoryRateLimiter;
import io.github.b077as.summer.security.MemoryRefreshStore;
import io.github.b077as.summer.security.MemoryResetStore;
import io.github.b077as.summer.security.MemorySessionStore;
import io.github.b077as.summer.security.RateLimiter;
import io.github.b077as.summer.security.RedisLoginAttempts;
import io.github.b077as.summer.security.RedisRateLimiter;
import io.github.b077as.summer.security.RedisRefreshStore;
import io.github.b077as.summer.security.RedisResetStore;
import io.github.b077as.summer.security.RedisSessionStore;
import io.github.b077as.summer.security.RefreshStore;
import io.github.b077as.summer.security.ResetStore;
import io.github.b077as.summer.security.SecondFactorStore;
import io.github.b077as.summer.security.SessionStore;
import io.github.b077as.summer.security.SessionStore.Session;
import io.github.b077as.summer.security.Sessions;
import io.github.b077as.summer.security.TooManyAttempts;
import io.github.b077as.summer.web.HttpError;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code security.store=redis}: the same rules as in memory and in a database, with {@code -Dsummer.test.redis=<url>}. */
@Timeout(60)
class RedisStoresTest {
    @TempDir Path dir;
    private final List<Redis> open = new ArrayList<>();
    private final String prefix = "test-[s]*" + System.nanoTime() + ":";      // with what means something in a pattern

    private static String url() {
        String url = System.getProperty("summer.test.redis");
        Assumptions.assumeTrue(url != null, "no Redis given");
        return url;
    }

    private Redis redis() {
        Redis redis = new Redis(url(), "", "", Duration.ofSeconds(5), prefix, "1MB", "", false, "", "");
        open.add(redis);
        return redis;
    }

    @AfterEach void close() {
        for (Redis redis : open) {
            redis.script("for _, k in ipairs(redis.call('KEYS', 'test-*')) do if string.sub(k, 1, #ARGV[1]) == ARGV[1] then redis.call('DEL', k) end end", List.of(), prefix);
            redis.close();
        }
    }

    private DataSource h2() { return TestDb.at(TestDb.fresh(null)); }

    private static <T> List<T> together(int n, IntFunction<Callable<T>> task) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> all = new ArrayList<>();
            for (int i = 0; i < n; i++) all.add(threads.submit(task.apply(i)));
            List<T> out = new ArrayList<>();
            for (Future<T> f : all) out.add(f.get());
            return out;
        }
    }

    // ---------------------------------------------------------------- the same everywhere

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "redis"})
    void sessions(String where) {
        Duration hour = Duration.ofHours(1);
        SessionStore s = switch (where) {
            case "memory" -> new MemorySessionStore(3);
            case "h2" -> new JdbcSessionStore(h2(), hour, hour, 3, true);
            default -> new RedisSessionStore(redis(), hour, hour, 3);
        };
        long now = System.currentTimeMillis();
        String odd = "\u00e0nn \ud83d\ude00\r\n*'";
        s.put("k", new Session(odd, now, now + 1, 0, true));
        assertEquals(new Session(odd, now, now + 1, 0, true), s.get("k"));
        assertNull(s.get("none"));
        s.touch("k", now + 9);
        assertEquals(now + 9, s.get("k").used());
        assertEquals(Set.of("k"), s.list(odd).keySet());
        assertEquals(now + 9, s.list(odd).get("k").used());
        s.remove("k");
        s.touch("k", now + 10);
        assertNull(s.get("k"), "what was logged out does not come back");
        assertTrue(s.list(odd).isEmpty());
        s.remove("k");

        // the one not used for the longest time goes, and only of this user
        s.put("other", new Session("bob", now - 1000, now - 1000));
        for (int i = 0; i < 3; i++) s.put("s" + i, new Session("ann", now, now + i));
        s.touch("s0", now + 50);
        s.put("s3", new Session("ann", now, now + 3));
        assertEquals(Set.of("s0", "s2", "s3"), s.list("ann").keySet());
        assertNull(s.get("s1"));
        s.put("late", new Session("ann", now, now - 500));
        assertNotNull(s.get("late"), "never the new one");
        assertEquals(3, s.list("ann").size());

        s.removeAll("ann");
        assertTrue(s.list("ann").isEmpty());
        assertNull(s.get("s0"));
        assertNotNull(s.get("other"));
        s.clear();
        assertNull(s.get("other"));
        assertTrue(s.list("bob").isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "redis"})
    void aChangedUserHasANewVersion(String where) {
        Duration hour = Duration.ofHours(1);
        SessionStore s = where.equals("h2") ? new JdbcSessionStore(h2(), hour, hour, 50, true) : new RedisSessionStore(redis(), hour, hour, 50);
        long now = System.currentTimeMillis();
        s.put("a", new Session("ann", now, now));
        s.put("b", new Session("bob", now, now));
        long before = s.get("a").version();
        s.changed("ann");
        long after = s.get("a").version();
        assertTrue(after != before);
        assertEquals(before, s.get("b").version());
        s.put("a2", new Session("ann", now, now));
        assertEquals(after, s.get("a2").version(), "a new login is of the same version");
        s.touch("a", now + 1);
        assertEquals(after, s.get("a").version());
        s.changed("nobody");
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "redis"})
    void refreshTokens(String where) {
        RefreshStore s = switch (where) {
            case "memory" -> new MemoryRefreshStore();
            case "h2" -> new JdbcRefreshStore(h2(), true);
            default -> new RedisRefreshStore(redis());
        };
        long now = System.currentTimeMillis();
        s.create("l", "ann", "h1", now + 60_000);
        assertNull(s.rotate("l", "h0", "h2", now));
        assertNull(s.rotate("x", "h1", "h2", now));
        assertEquals("ann", s.rotate("l", "h1", "h2", now));
        assertNull(s.rotate("l", "h1", "h3", now), "used");
        assertNull(s.rotate("l", "h2", "h3", now + 60_000), "over");
        assertNull(s.revoke("l", now + 60_000));
        s.create("l", "ann", "h1", now + 60_000);
        assertEquals("ann", s.revoke("l", now));
        assertNull(s.revoke("l", now));
        for (int i = 0; i < 4; i++) s.create("l" + i, "ann", "h", now + 60_000 + i);
        s.create("b", "bob", "h", now + 60_000);
        s.revokeOthers("ann", Set.of("l1", "l2", "b"));
        assertNull(s.revoke("l0", now));
        assertEquals("ann", s.revoke("l1", now));
        s.revokeAll("ann");
        assertNull(s.revoke("l2", now));
        assertEquals("bob", s.rotate("b", "h", "h2", now));
        for (int i = 0; i < 51; i++) s.create("m" + i, "carl", "h", now + 60_000 + (i == 50 ? -5 : i));
        assertNull(s.revoke("m0", now), "fifty at most, and the one that ends first goes");
        assertEquals("carl", s.revoke("m50", now), "but not the new one");
        assertEquals("carl", s.revoke("m1", now));
        s.clear();
        assertNull(s.revoke("b", now));
        assertNull(s.revoke("m2", now));
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "redis"})
    void failedLogins(String where) {
        LoginAttempts s = switch (where) {
            case "memory" -> new MemoryLoginAttempts(3);
            case "h2" -> new JdbcLoginAttempts(h2(), 3, true);
            default -> new RedisLoginAttempts(redis(), 3);
        };
        for (int i = 0; i < 3; i++) assertEquals(0, s.attempt("ann", "1", null));
        long wait = s.attempt("ann", "1", null);
        assertTrue(wait > 890 && wait <= 900, "for a quarter of an hour, not " + wait);
        assertEquals(0, s.attempt("bob", "1", null));
        assertEquals(0, s.attempt("ann", "2", null));
        s.succeeded("ann", "2", "phone");
        for (int i = 0; i < 3; i++) assertEquals(0, s.attempt("ann", "2", null), "begins again");
        assertTrue(s.attempt("ann", "2", null) > 0);
        // a browser that is known is counted by itself
        for (int i = 0; i < 3; i++) assertEquals(0, s.attempt("ann", "2", "phone"));
        assertTrue(s.attempt("ann", "2", "phone") > 0);
        s.succeeded("ann", "2", "phone");
        assertEquals(0, s.attempt("ann", "2", "phone"));
        assertTrue(s.attempt("ann", "2", "stranger") > 0, "one that nobody knows is a stranger");
        assertTrue(s.attempt("ann", "1", "") > 0);
        // twelve from one address, whoever is meant
        for (int i = 0; i < 12; i++) assertEquals(0, s.attempt("u" + i, "9", null));
        assertTrue(s.attempt("u99", "9", null) > 0);
        // sixty for one name, from wherever
        for (int i = 0; i < 60; i++) assertEquals(0, s.attempt("target", "t" + i, null));
        assertTrue(s.attempt("target", "t99", null) > 0);
        // ten devices are remembered
        for (int i = 0; i < 11; i++) {
            s.succeeded("eve", "5", "d" + i);
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
        for (int i = 0; i < 3; i++) assertEquals(0, s.attempt("eve", "5", null));
        assertTrue(s.attempt("eve", "5", "d0") > 0, "the first is forgotten");
        assertEquals(0, s.attempt("eve", "5", "d10"));
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "redis"})
    void rates(String where) throws Exception {
        RateLimiter s = switch (where) {
            case "memory" -> new MemoryRateLimiter();
            case "h2" -> new JdbcRateLimiter(h2(), true);
            default -> new RedisRateLimiter(redis());
        };
        for (int i = 0; i < 5; i++) s.check("k", 5, Duration.ofHours(1));
        var refused = assertThrows(TooManyAttempts.class, () -> s.check("k", 5, Duration.ofHours(1)));
        long after = Long.parseLong(refused.headers().get("Retry-After"));
        assertTrue(after > 710 && after <= 720, "one more every twelve minutes, not " + after);
        s.check("other", 5, Duration.ofHours(1));
        s.check("long", 1, Duration.ofDays(3650));
        assertThrows(TooManyAttempts.class, () -> s.check("long", 1, Duration.ofDays(3650)));
        for (int i = 0; i < 2; i++) s.check("short", 2, Duration.ofMillis(400));
        assertThrows(TooManyAttempts.class, () -> s.check("short", 2, Duration.ofMillis(400)));
        Thread.sleep(230);
        s.check("short", 2, Duration.ofMillis(400));
        assertThrows(TooManyAttempts.class, () -> s.check("short", 2, Duration.ofMillis(400)));
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "redis"})
    void resets(String where) {
        ResetStore s = switch (where) {
            case "memory" -> new MemoryResetStore();
            case "h2" -> new JdbcResetStore(h2(), true);
            default -> new RedisResetStore(redis());
        };
        long now = System.currentTimeMillis();
        s.put("ann smith", "t1", now + 60_000);
        assertEquals(Optional.of("ann smith"), s.find("t1", now));
        assertEquals(Optional.empty(), s.find("t1", now + 60_000));
        s.put("ann smith", "t2", now + 60_000);
        assertEquals(Optional.empty(), s.find("t1", now));
        assertFalse(s.take("t1"));
        assertTrue(s.take("t2"));
        assertFalse(s.take("t2"));
        s.put("bob", "t3", now - 1);
        assertEquals(Optional.empty(), s.find("t3", now));
        s.put("bob", "t4", now + 60_000);
        assertEquals(Optional.of("bob"), s.find("t4", now));
    }

    // ---------------------------------------------------------------- in Redis

    @Test void whatHappensAtOnceIsCountedOnce() throws Exception {
        List<Redis> two = List.of(redis(), redis());
        var attempts = two.stream().map(r -> new RedisLoginAttempts(r, 5)).toList();
        assertEquals(5, together(200, i -> () -> attempts.get(i % 2).attempt("ann", "192.0.2.1", null)).stream().filter(w -> w == 0).count());
        var rates = two.stream().map(RedisRateLimiter::new).toList();
        assertEquals(5, together(200, i -> () -> {
            try {
                rates.get(i % 2).check("k", 5, Duration.ofHours(1));
                return true;
            } catch (TooManyAttempts refused) {
                return false;
            }
        }).stream().filter(x -> x).count());
        long now = System.currentTimeMillis();
        var refresh = two.stream().map(RedisRefreshStore::new).toList();
        refresh.getFirst().create("login", "ann", "first", now + 60_000);
        assertEquals(1, together(100, i -> () -> Optional.ofNullable(refresh.get(i % 2).rotate("login", "first", "next" + i, now))).stream().filter(Optional::isPresent).count());
        var resets = two.stream().map(RedisResetStore::new).toList();
        together(20, i -> () -> { resets.get(i % 2).put("ann", "t" + i, now + 60_000); return true; });
        assertEquals(1, together(40, i -> () -> resets.get(i % 2).take("t" + i / 2)).stream().filter(x -> x).count(), "one is left, and good once");
        var sessions = two.stream().map(r -> new RedisSessionStore(r, Duration.ofHours(1), Duration.ofHours(1), 5)).toList();
        together(200, i -> () -> { sessions.get(i % 2).put("s" + i, new Session("ann", now, now + i)); return true; });
        assertEquals(5, sessions.getFirst().list("ann").size());
    }

    /** Nothing stays for ever, or Redis would fill up with those who never come back. */
    @Test void everythingEnds() {
        Redis redis = redis();
        long now = System.currentTimeMillis();
        var sessions = new RedisSessionStore(redis, Duration.ofHours(1), Duration.ofHours(2), 5);
        sessions.changed("ann");
        sessions.put("k", new Session("ann", now, now));
        sessions.touch("k", now + 1);
        sessions.changed("ann");
        new RedisRefreshStore(redis).create("l", "ann", "h", now + 60_000);
        var attempts = new RedisLoginAttempts(redis, 5);
        attempts.attempt("ann", "1", null);
        attempts.succeeded("ann", "1", "phone");
        attempts.attempt("ann", "1", "phone");
        new RedisRateLimiter(redis).check("k", 5, Duration.ofMinutes(1));
        new RedisResetStore(redis).put("ann", "t", now + 60_000);
        var keys = new java.util.HashSet<String>();
        redis.scan("test-*", found -> found.stream().filter(k -> k.startsWith(prefix)).forEach(keys::add));
        assertTrue(keys.size() >= 11, keys.toString());
        for (String key : keys) assertTrue((Long) redis.run("PTTL", key) > 0, key);
    }

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; ";

    private Compile application(String use) throws Exception {
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t",
                IMPORTS + "@App @Use({io.github.b077as.summer.redis.Redis.class, FormLogin.class" + use + "}) public class Main { }",
                IMPORTS + "public record Account(String id, String passwordHash) implements User { }",
                IMPORTS + "@Component public class Accounts implements UserStore { private final String hash = Passwords.hash(\"secret\");"
                        + " public Optional<Account> byId(String id) { return Optional.of(new Account(id, hash)); }"
                        + " public Optional<Account> byLogin(String login) { return byId(login); } }",
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.user(Account.class).id(); }"
                        + " @Get(\"/open\") @Public String open() { return \"open\"; } }").expectSuccess();
    }

    private Summer.Builder app(Compile c) throws Exception {
        return c.app("t.MainWiring").property("redis.url", url()).property("redis.prefix", prefix).property("security.store", "redis");
    }

    private static InProcess.Result me(Container app, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(app.get(Handler.class)); }

    private static String login(Container app) {
        var in = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").body("login=ann&password=secret").send(app.get(Handler.class));
        assertEquals(204, in.status(), in.text());
        return in.header("Set-Cookie").split(";")[0];
    }

    @Test void aLoginOnOneServerIsGoodOnTheOther() throws Exception {
        redis();
        Compile c = application("");
        String cookie;
        try (Container one = app(c).start(); Container other = app(c).start()) {
            assertInstanceOf(RedisSessionStore.class, one.get(SessionStore.class));
            assertInstanceOf(RedisLoginAttempts.class, one.get(LoginAttempts.class));
            assertInstanceOf(RedisRateLimiter.class, one.get(RateLimiter.class));
            cookie = login(one);
            assertEquals("ann", me(other, cookie).text());
        }
        try (Container again = app(c).start(); Container other = app(c).start()) {
            assertEquals("ann", me(again, cookie).text(), "after a restart");
            other.get(Sessions.class).logoutAll("ann");
            assertEquals(401, me(again, cookie).status());
        }
    }

    /** Not knowing who somebody is neither lets them in nor logs them out. */
    @Test void withoutRedisNobodyGetsIn() throws Exception {
        redis();
        Compile c = application("");
        int port;
        try (ServerSocket free = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = free.getLocalPort();
        }
        String said = assertThrows(RuntimeException.class, () -> app(c).property("redis.url", "redis://127.0.0.1:" + port).property("redis.timeout", "300ms").start()).toString();
        assertTrue(said.contains("cannot connect to Redis"), said);
        try (Container app = app(c).start()) {
            String cookie = login(app);
            app.get(Redis.class).close();
            assertEquals(503, me(app, cookie).status());
            assertEquals(503, InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").body("login=ann&password=secret").send(app.get(Handler.class)).status());
            assertFalse(me(app, cookie).text().toLowerCase(java.util.Locale.ROOT).contains("redis"), "nobody outside needs to know");
            assertEquals("open", InProcess.get("/open").send(app.get(Handler.class)).text());
        }
        assertThrows(HttpError.class, () -> {
            Redis gone = redis();
            gone.close();
            open.remove(gone);
            new RedisSessionStore(gone, Duration.ofHours(1), Duration.ofHours(1), 5).get("k");
        });
    }

    @Test void secondFactorsStayInTheDatabase() throws Exception {
        redis();
        String key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        Compile without = application(", Totp.class");
        Throwable refused = assertThrows(RuntimeException.class, () -> app(without).property("security.totp.key", key).start());
        StringBuilder said = new StringBuilder();
        for (Throwable t = refused; t != null; t = t.getCause()) said.append(t.getMessage());
        assertTrue(said.toString().contains("second factors have to outlive Redis"), said.toString());
        Compile with = application(", Totp.class, io.github.b077as.summer.data.Database.class");
        try (Container app = app(with).property("security.totp.key", key).property("db.url", TestDb.fresh(null)).start()) {
            assertInstanceOf(JdbcSecondFactorStore.class, app.get(SecondFactorStore.class));
            assertInstanceOf(RedisSessionStore.class, app.get(SessionStore.class));
        }
    }

    // ---------------------------------------------------------------- several servers

    @Test void oneOfSeveralServers() throws Exception {
        redis();
        String holder = "@Component public class Holder { public final io.github.b077as.summer.redis.Redis main; public final io.github.b077as.summer.redis.Redis blog;"
                + " public Holder(io.github.b077as.summer.redis.Redis redis, io.github.b077as.summer.redis.Redis blog) { main = redis; this.blog = blog; }"
                + " @Cached(\"1m\") public String text() { return \"x\"; } }";
        String use = IMPORTS + "@App @Use({io.github.b077as.summer.redis.Redis.class, FormLogin.class}) @io.github.b077as.summer.redis.RedisServers(\"blog\") public class Main { }";
        Compile c = new Compile(dir.resolve("several")).sources("t", use, holder,
                IMPORTS + "@Component public class Accounts implements UserStore { public Optional<User> byId(String id) { return Optional.empty(); }"
                        + " public Optional<User> byLogin(String login) { return Optional.empty(); } }").expectSuccess();
        try (Container app = c.app("t.MainWiring").property("redis.url", url()).property("redis.prefix", prefix + "main:").property("redis.blog.url", url())
                .property("redis.blog.prefix", prefix + "blog:").property("security.store", "blog").property("cache.store", "blog").start()) {
            Object h = app.get(c.type("t.Holder"));
            Redis main = (Redis) h.getClass().getField("main").get(h);
            Redis blog = (Redis) h.getClass().getField("blog").get(h);
            assertEquals(prefix + "main:x", main.key("x"));
            assertEquals(prefix + "blog:x", blog.key("x"));
            assertEquals("redis", main.name());
            assertEquals("redis-blog", blog.name());
            app.get(SessionStore.class).put("k", new Session("ann", 1, 1));
            assertEquals(1L, main.run("EXISTS", prefix + "blog:summer:session:k"));
            h.getClass().getMethod("text").invoke(h);
            assertEquals(1L, main.run("EXISTS", prefix + "blog:summer:cache:t.Holder.text"));
        }
        for (String[] wrong : new String[][] {{"url", "is not a name for a server"}, {"Blog", "is not a name for a server"}, {"a\", \"a", "twice"}}) {
            Compile no = new Compile(dir.resolve("no" + System.nanoTime())).sources("t",
                    "@App @Use(io.github.b077as.summer.redis.Redis.class) @io.github.b077as.summer.redis.RedisServers({\"" + wrong[0] + "\"}) public class Main { }");
            assertTrue(no.errors().contains(wrong[1]), no.errors());
        }
        Compile alone = new Compile(dir.resolve("alone")).sources("t", "@App @io.github.b077as.summer.redis.RedisServers(\"blog\") public class Main { }");
        assertTrue(alone.errors().contains("add @Use(Redis.class)"), alone.errors());
        Compile both = new Compile(dir.resolve("both")).sources("t", "@App @Use({io.github.b077as.summer.redis.Redis.class, io.github.b077as.summer.data.Database.class})"
                + " @io.github.b077as.summer.redis.RedisServers(\"blog\") @io.github.b077as.summer.data.Databases(\"blog\") public class Main { }");
        assertTrue(both.errors().contains("is one of @Databases already"), both.errors());
        Compile which = new Compile(dir.resolve("which")).sources("t", "@App @Use(io.github.b077as.summer.redis.Redis.class) @io.github.b077as.summer.redis.RedisServers(\"blog\") public class Main { }",
                "@Component public class Holder { public Holder(io.github.b077as.summer.redis.Redis something) { } }");
        assertTrue(which.errors().contains("name the parameter after one of them"), which.errors());
    }
}
