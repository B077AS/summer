package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.scheduler.JdbcJobStore;
import io.github.b077as.summer.scheduler.JobStore;
import io.github.b077as.summer.scheduler.MemoryJobStore;
import io.github.b077as.summer.security.JdbcLoginAttempts;
import io.github.b077as.summer.security.JdbcRateLimiter;
import io.github.b077as.summer.security.JdbcSessionStore;
import io.github.b077as.summer.security.LoginAttempts;
import io.github.b077as.summer.security.MemorySessionStore;
import io.github.b077as.summer.security.RateLimiter;
import io.github.b077as.summer.security.SessionStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code security.store} and {@code scheduler.store}: memory or database, decided at the start. */
class StoreChoiceTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.web.*; import io.github.b077as.summer.security.*; import io.github.b077as.summer.scheduler.*; ";
    private static final String USERS = IMPORTS + "@Component public class Accounts implements UserStore { public Optional<User> byId(String id) { return Optional.empty(); }"
            + " public Optional<User> byLogin(String login) { return Optional.empty(); } }";
    private static final String DATA = "io.github.b077as.summer.data.Database.class";

    private Compile compile(String use, String... more) throws Exception {
        String[] all = new String[more.length + 2];
        all[0] = IMPORTS + "@App @Use({FormLogin.class, Scheduler.class" + use + "}) public class Main { }";
        all[1] = USERS;
        for (int i = 0; i < more.length; i++) all[i + 2] = IMPORTS + more[i];
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t", all).expectSuccess();
    }

    private static String fresh() { return "jdbc:h2:mem:s" + System.nanoTime() + ";DB_CLOSE_DELAY=-1"; }

    private static String refused(Summer.Builder app) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = assertThrows(RuntimeException.class, app::start); t != null; t = t.getCause()) all.append(t.getMessage()).append('\n');
        return all.toString();
    }

    @Test void memoryUnlessItIsSet() throws Exception {
        Compile c = compile(", " + DATA);
        try (Container app = c.app("t.MainWiring").property("db.url", fresh()).start()) {
            assertInstanceOf(MemorySessionStore.class, app.get(SessionStore.class));
            assertInstanceOf(MemoryJobStore.class, app.get(JobStore.class));
        }
        // each for itself
        try (Container app = c.app("t.MainWiring").property("db.url", fresh()).property("security.store", "database").start()) {
            assertInstanceOf(JdbcSessionStore.class, app.get(SessionStore.class));
            assertInstanceOf(JdbcLoginAttempts.class, app.get(LoginAttempts.class));
            assertInstanceOf(JdbcRateLimiter.class, app.get(RateLimiter.class));
            assertInstanceOf(MemoryJobStore.class, app.get(JobStore.class));
        }
        try (Container app = c.app("t.MainWiring").property("db.url", fresh()).property("scheduler.store", "database").start()) {
            assertInstanceOf(MemorySessionStore.class, app.get(SessionStore.class));
            assertInstanceOf(JdbcJobStore.class, app.get(JobStore.class));
        }
    }

    @Test void aWrongChoiceStopsTheStart() throws Exception {
        Compile c = compile("");
        c.app("t.MainWiring").start().close();
        for (String part : new String[] {"security", "events", "cache"}) {
            String none = refused(c.app("t.MainWiring").property(part + ".store", "redis"));
            assertTrue(none.contains(part + ".store=redis needs Redis: add Redis.class, from summer-redis, to your @Use"), none);
        }
        String jobs = refused(c.app("t.MainWiring").property("scheduler.store", "redis"));
        assertTrue(jobs.contains("scheduler.store is neither memory nor database"), jobs);
        for (String part : new String[] {"security", "scheduler"}) {
            String none = refused(c.app("t.MainWiring").property(part + ".store", "database"));
            assertTrue(none.contains(part + ".store=database needs a database: add Database.class"), none);
            String wrong = refused(c.app("t.MainWiring").property(part + ".store", "databse"));
            assertTrue(wrong.contains(part + ".store is neither memory nor database"), wrong);
        }
    }

    /** An application with two databases of its own compiles, and says which one is meant. */
    @Test void ofSeveralTheOneThatIsNamed() throws Exception {
        String source = " @Provide javax.sql.DataSource %s(@Config(\"db.url\") String url) { return io.github.b077as.summer.processor.TestDb.at(url); }";
        for (String name : new String[] {"dataSource", "orders"}) {
            Compile c = compile("", "@Module public class Two {" + source.formatted(name) + source.formatted("archive") + " }");
            try (Container app = c.app("t.MainWiring").property("db.url", TestDb.fresh()).start()) {
                assertInstanceOf(MemorySessionStore.class, app.get(SessionStore.class));
            }
            try (Container app = c.app("t.MainWiring").property("db.url", TestDb.fresh()).property("security.store", "archive").start()) {
                assertInstanceOf(JdbcSessionStore.class, app.get(SessionStore.class));
            }
            var shared = c.app("t.MainWiring").property("db.url", TestDb.fresh()).property("security.store", "database");
            if (name.equals("orders")) {
                String said = refused(shared);
                assertTrue(said.contains("of several, one named dataSource"), said);
            } else {
                try (Container app = shared.start()) {
                    assertInstanceOf(JdbcSessionStore.class, app.get(SessionStore.class));
                }
            }
        }
    }

    /** Each may be in a database of its own, by name; the others are untouched. */
    @Test void inAnotherDatabaseByItsName() throws Exception {
        Compile c = new Compile(dir.resolve("named")).sources("t", IMPORTS + "@App @Use({FormLogin.class, Scheduler.class, " + DATA + "})"
                + " @io.github.b077as.summer.data.Databases({\"people\", \"work\"}) public class Main { }", USERS).expectSuccess();
        String main = fresh(), people = fresh(), work = fresh();
        try (Container app = c.app("t.MainWiring").property("db.url", main).property("db.people.url", people).property("db.work.url", work)
                .property("security.store", "people").property("scheduler.store", "work").start()) {
            assertInstanceOf(JdbcSessionStore.class, app.get(SessionStore.class));
            assertInstanceOf(JdbcJobStore.class, app.get(JobStore.class));
            assertEquals(java.util.Set.of(), tables(main));
            assertTrue(tables(people).contains("summer_sessions") && !tables(people).contains("summer_jobs"), "people " + tables(people) + " work " + tables(work) + " main " + tables(main));
            assertEquals(java.util.Set.of("summer_jobs"), tables(work));
        }
        String said = refused(c.app("t.MainWiring").property("db.url", main).property("db.people.url", people).property("db.work.url", work).property("security.store", "peple"));
        assertTrue(said.contains("nor the name of one of your databases"), said);
        for (String name : new String[] {"memory", "database"}) {
            Compile taken = new Compile(dir.resolve(name)).sources("t", "@App @Use(" + DATA + ") @io.github.b077as.summer.data.Databases(\"" + name + "\") public class Main { }");
            assertTrue(taken.errors().contains("is not a name for a database"), taken.errors());
        }
    }

    /** What the stores and the scheduler made there. */
    private static java.util.Set<String> tables(String url) throws Exception {
        java.util.Set<String> out = new java.util.TreeSet<>();
        try (var c = java.sql.DriverManager.getConnection(url); var rows = c.getMetaData().getTables(null, null, null, null)) {
            while (rows.next()) {
                String table = rows.getString(3).toLowerCase(java.util.Locale.ROOT);
                if (table.matches("summer_(?!schema|changes).*")) out.add(table);
            }
        }
        return out;
    }

    @Test void aStoreOfTheApplicationsOwnWins() throws Exception {
        Compile c = compile(", " + DATA, "@Component public class Mine extends MemorySessionStore { public Mine() { super(5); } }");
        try (Container app = c.app("t.MainWiring").property("db.url", fresh()).property("security.store", "database").start()) {
            assertEquals("t.Mine", app.get(SessionStore.class).getClass().getName());
            assertInstanceOf(JdbcLoginAttempts.class, app.get(LoginAttempts.class));
        }
    }

    /** In memory a restart would lock everybody out, or let them in without it. */
    @Test void secondFactorsAreNotKeptInMemory() throws Exception {
        Compile c = compile(", Totp.class, " + DATA);
        String key = java.util.Base64.getEncoder().encodeToString(new byte[32]);
        String said = refused(c.app("t.MainWiring").property("db.url", fresh()).property("security.totp.key", key));
        assertTrue(said.contains("second factors have to outlive a restart: set security.store=database"), said);
        c.app("t.MainWiring").property("db.url", fresh()).property("security.totp.key", key).property("security.store", "database").start().close();
    }
}
