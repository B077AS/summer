package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.http.Handler;
import io.github.b077as.summer.http.InProcess;
import io.github.b077as.summer.security.JdbcLoginAttempts;
import io.github.b077as.summer.security.JdbcRateLimiter;
import io.github.b077as.summer.security.JdbcRefreshStore;
import io.github.b077as.summer.security.JdbcResetStore;
import io.github.b077as.summer.security.JdbcSecondFactorStore;
import io.github.b077as.summer.security.JdbcSessionStore;
import io.github.b077as.summer.security.SecondFactorStore.Factor;
import io.github.b077as.summer.security.SessionStore.Session;
import io.github.b077as.summer.security.Sessions;
import io.github.b077as.summer.security.TooManyAttempts;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@code JdbcStores} keeps, on every database, through the pool of summer-data as an application has it. */
class StoresTest {
    @TempDir Path dir;

    private String url(String kind) {
        if (kind.equals("h2")) return TestDb.fresh(null);
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        return TestDb.fresh(real);
    }

    private static JdbcSessionStore sessions(Pool pool) { return new JdbcSessionStore(pool, Duration.ofHours(1), Duration.ofHours(1), 50, true); }

    /** Every task at once, half of them on each instance. */
    private static <T> List<T> together(int n, java.util.function.IntFunction<Callable<T>> task) throws Exception {
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> all = new ArrayList<>();
            for (int i = 0; i < n; i++) all.add(threads.submit(task.apply(i)));
            List<T> out = new ArrayList<>();
            for (Future<T> f : all) out.add(f.get());
            return out;
        }
    }

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; ";

    /** Two containers of one application: tables made at the start, a login on one good on the other and after a restart. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void sessionsAreSharedAndOutliveARestart(String kind) throws Exception {
        String url = url(kind);
        Compile c = new Compile(dir.resolve("c" + System.nanoTime())).sources("t",
                IMPORTS + "@App @Use({io.github.b077as.summer.data.Database.class, FormLogin.class, JdbcStores.class}) public class Main { }",
                IMPORTS + "public record Account(String id, String passwordHash) implements User { }",
                IMPORTS + "@Component public class Accounts implements UserStore { private final String hash = Passwords.hash(\"secret\");"
                        + " public Optional<Account> byId(String id) { return Optional.of(new Account(id, hash)); }"
                        + " public Optional<Account> byLogin(String login) { return byId(login); } }",
                IMPORTS + "@Controller public class Api { @Get(\"/me\") String me() { return Auth.user(Account.class).id(); } }").expectSuccess();
        // started together, as containers are
        List<Container> two = together(2, i -> () -> c.app("t.MainWiring").property("db.url", url).start());
        String cookie;
        try (Container one = two.get(0); Container other = two.get(1)) {
            var in = InProcess.post("/login").header("Content-Type", "application/x-www-form-urlencoded").body("login=ann&password=secret").send(one.get(Handler.class));
            assertEquals(204, in.status(), in.text());
            cookie = in.header("Set-Cookie").split(";")[0];
            assertEquals("ann", me(other, cookie).text());
        }
        try (Container again = c.app("t.MainWiring").property("db.url", url).start();
             Container other = c.app("t.MainWiring").property("db.url", url).start()) {
            assertEquals("ann", me(again, cookie).text(), "after a restart");
            other.get(Sessions.class).logoutAll("ann");
            assertEquals(401, me(again, cookie).status());
        }
    }

    private static InProcess.Result me(Container app, String cookie) { return InProcess.get("/me").header("Cookie", cookie).send(app.get(Handler.class)); }

    /** MySQL and MariaDB hold them to be one name unless the tables say otherwise. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void usersWhoseIdsOnlyLookAlikeAreDifferent(String kind) {
        try (Pool pool = Pool.of(url(kind), "", "", 4)) {
            var sessions = sessions(pool);
            var factors = new JdbcSecondFactorStore(pool, true);
            var refresh = new JdbcRefreshStore(pool, true);
            var resets = new JdbcResetStore(pool, true);
            long now = System.currentTimeMillis();
            List<String> ids = List.of("ann", "Ann", "\u00e0nn", "ann ", "\ud83d\ude00", "\ud83d\ude01");
            for (String id : ids) {
                sessions.put("s" + id.hashCode(), new Session(id, now, now));
                factors.put(id, new Factor("secret of " + id, true, 0, Set.of("code")));
                refresh.create("r" + id.hashCode(), id, "h", now + 60_000);
                resets.put(id, "t" + id.hashCode(), now + 60_000);
            }
            for (String id : ids) {
                assertEquals(1, sessions.list(id).size(), id);
                assertEquals("secret of " + id, factors.get(id).orElseThrow().secret());
                assertEquals(Optional.of(id), resets.find("t" + id.hashCode(), now));
            }
            sessions.changed("ann");
            sessions.removeAll("ann");
            refresh.revokeAll("ann");
            factors.remove("ann");
            assertNull(sessions.get("s" + "ann".hashCode()));
            for (String id : ids.subList(1, ids.size())) {
                assertEquals(0, sessions.get("s" + id.hashCode()).version(), id);
                assertTrue(factors.spend(id, "code"), id);
                assertEquals(id, refresh.revoke("r" + id.hashCode(), now));
            }
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aResetIsTakenOnceAndReplacesTheOneBefore(String kind) throws Exception {
        String url = url(kind);
        try (Pool a = Pool.of(url, "", "", 5); Pool b = Pool.of(url, "", "", 5)) {
            var resets = List.of(new JdbcResetStore(a, true), new JdbcResetStore(b, true));
            long now = System.currentTimeMillis();
            resets.getFirst().put("old", "expired", now - 1);
            resets.getFirst().put("ann", "first", now + 60_000);
            resets.getLast().put("ann", "second", now + 60_000);
            assertEquals(Optional.empty(), resets.getFirst().find("first", now));
            assertFalse(resets.getFirst().take("first"));
            assertFalse(resets.getFirst().take("expired"), "cleared away");
            assertEquals(1, together(20, i -> () -> resets.get(i % 2).take("second")).stream().filter(x -> x).count());
        }
    }

    /** Two instances, each with its own connections. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void whatHappensAtOnceIsCountedOnce(String kind) throws Exception {
        String url = url(kind);
        try (Pool a = Pool.of(url, "", "", 5); Pool b = Pool.of(url, "", "", 5)) {
            var attempts = List.of(new JdbcLoginAttempts(a, 5, true), new JdbcLoginAttempts(b, 5, true));
            assertEquals(5, together(40, i -> () -> attempts.get(i % 2).attempt("ann", "192.0.2.1", null)).stream().filter(w -> w == 0).count());

            var rates = List.of(new JdbcRateLimiter(a, true), new JdbcRateLimiter(b, true));
            assertEquals(5, together(40, i -> () -> {
                try {
                    rates.get(i % 2).check("k", 5, Duration.ofHours(1));
                    return true;
                } catch (TooManyAttempts refused) {
                    return false;
                }
            }).stream().filter(x -> x).count());

            long now = System.currentTimeMillis();
            var refresh = List.of(new JdbcRefreshStore(a, true), new JdbcRefreshStore(b, true));
            refresh.getFirst().create("login", "ann", "first", now + 60_000);
            assertEquals(1, together(20, i -> () -> Optional.ofNullable(refresh.get(i % 2).rotate("login", "first", "next" + i, now))).stream().filter(Optional::isPresent).count());

            var factors = List.of(new JdbcSecondFactorStore(a, true), new JdbcSecondFactorStore(b, true));
            factors.getFirst().put("ann", new Factor("s", true, 1, Set.of("code")));
            assertEquals(1, together(20, i -> () -> factors.get(i % 2).spend("ann", "code")).stream().filter(x -> x).count());
            assertEquals(1, together(20, i -> () -> factors.get(i % 2).use("ann", 2)).stream().filter(x -> x).count());

            // setting one up in two tabs: one of them counts, and neither fails
            together(20, i -> () -> { factors.get(i % 2).put("bob", new Factor("s" + i, false, 0, Set.of("c" + i))); return true; });
            assertTrue(factors.getFirst().get("bob").isPresent());

            var resets = List.of(new JdbcResetStore(a, true), new JdbcResetStore(b, true));
            together(20, i -> () -> { resets.get(i % 2).put("ann", "t" + i, now + 60_000); return true; });

            assertEquals(1L, IntStream.range(0, 20).filter(i -> resets.getFirst().take("t" + i)).count(), "one is left, and good once");

            // counted, and forgotten by a right login, at the same time
            together(20, i -> () -> {
                attempts.get(i % 2).attempt("bob", "192.0.2.7", null);
                attempts.get(i % 2).succeeded("bob", "192.0.2.7", null);
                return true;
            });

            var sessions = List.of(sessions(a), sessions(b));
            together(20, i -> () -> { sessions.get(i % 2).changed("ann"); return true; });
            sessions.getFirst().put("k", new Session("ann", now, now));
            assertEquals(20, sessions.getLast().get("k").version());
            // a busy site: logins, requests and logouts of many users
            together(200, i -> () -> {
                var s = sessions.get(i % 2);
                s.put("u" + i, new Session("user" + i % 20, now, now));
                assertNotNull(s.get("u" + i));
                s.touch("u" + i, now + i);
                if (i % 4 == 0) s.remove("u" + i);
                return true;
            });
            for (int i = 0; i < 200; i++) assertEquals(i % 4 != 0, sessions.get(i % 2).get("u" + i) != null, "u" + i);
            assertEquals(0, a.inUse() + b.inUse());
        }
    }

    /** The application holds one of two rows and wants the other, while the store has that one: the database rolls the store back. */
    @ParameterizedTest @ValueSource(strings = {"postgres", "mysql", "mariadb"})
    void aStatementRolledBackForADeadlockIsRepeated(String kind) throws Exception {
        String url = url(kind);
        try (Pool a = Pool.of(url, "", "", 2); Pool b = Pool.of(url, "", "", 2)) {
            var store = sessions(a);
            long now = System.currentTimeMillis();
            store.put("k1", new Session("ann", now, now));
            store.put("k2", new Session("ann", now, now));
            for (int i = 0; i < 20; i++) store.put("other" + i, new Session("bob" + i, now, now));
            try (var threads = Executors.newVirtualThreadPerTaskExecutor(); Connection mine = b.getConnection()) {
                mine.setAutoCommit(false);
                try (var sql = mine.createStatement()) {
                    // MySQL gives up the one that has changed less
                    sql.executeUpdate("UPDATE summer_sessions SET used = 1 WHERE id LIKE 'other%'");
                    sql.executeUpdate("UPDATE summer_sessions SET used = 1 WHERE id = 'k2'");
                    Future<?> removed = threads.submit(() -> store.removeAll("ann"));
                    Thread.sleep(500);
                    assertFalse(removed.isDone(), "it waits for k2");
                    sql.executeUpdate("UPDATE summer_sessions SET used = 1 WHERE id = 'k1'");
                    mine.commit();
                    removed.get();
                }
            }
            assertNull(store.get("k1"));
            assertNull(store.get("k2"));
        }
    }

    /** Or each login would read the sessions of everybody. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aUsersSessionsAreFoundByAnIndex(String kind) throws Exception {
        try (Pool pool = Pool.of(url(kind), "", "", 1)) {
            sessions(pool);
            sessions(pool);         // a second start finds it all there
            new JdbcRefreshStore(pool, true);
            try (Connection c = pool.getConnection()) {
                for (String table : List.of("summer_sessions", "summer_refresh")) {
                    boolean found = false;
                    for (String name : List.of(table, table.toUpperCase(java.util.Locale.ROOT))) {
                        try (var r = c.getMetaData().getIndexInfo(c.getCatalog(), null, name, false, true)) {
                            while (r.next()) found |= "user_id".equalsIgnoreCase(r.getString("COLUMN_NAME"));
                        }
                    }
                    assertTrue(found, table);
                }
            }
        }
    }

    /** Ours is 10 s. On H2 it is the connection's, and would have cut off the application's long queries. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void theApplicationsQueriesDoNotGetOurTimeLimit(String kind) throws Exception {
        try (Pool pool = Pool.of(url(kind), "", "", 1)) {
            sessions(pool).put("k", new Session("ann", System.currentTimeMillis(), System.currentTimeMillis()));
            assertNotNull(sessions(pool).get("k"));
            try (Connection c = pool.getConnection(); var s = c.createStatement()) {
                assertEquals(0, s.getQueryTimeout());
            }
        }
    }

    @Test void anotherDatabaseStopsTheStart() {
        try (Pool pool = Pool.of(url("h2"), "", "", 1)) {
            var oracle = (javax.sql.DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {javax.sql.DataSource.class}, (p, m, args) -> {
                Connection real = pool.getConnection();
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p2, m2, args2) -> {
                    if (!m2.getName().equals("getMetaData")) return m2.invoke(real, args2);
                    return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DatabaseMetaData.class}, (p3, m3, args3) ->
                            m3.getName().equals("getDatabaseProductName") ? "Oracle" : "23");
                });
            });
            String said = assertThrows(IllegalStateException.class, () -> new JdbcResetStore(oracle, true)).getMessage();
            assertTrue(said.contains("JdbcStores works with") && said.endsWith("not with Oracle"), said);
            assertFalse(said.contains("23"));
        }
    }
}
