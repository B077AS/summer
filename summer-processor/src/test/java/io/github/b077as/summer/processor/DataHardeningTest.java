package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.data.Transaction;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Hostile values, failures in the middle, and many callers at once. */
class DataHardeningTest {
    @TempDir Path dir;

    private String url(String kind) throws Exception {
        if (kind.equals("h2")) return "jdbc:h2:mem:h" + System.nanoTime() + ";DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(real); Statement s = c.createStatement()) {
            s.execute("drop table if exists accounts, child, parent, summer_schema, summer_changes cascade");
            s.execute("drop function if exists doubled");
            s.execute("drop table if exists summer_changes");
        }
        return real;
    }

    private Compile bank() throws Exception {
        String data = "import io.github.b077as.summer.data.*; ";
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t",
                data + "@App @Use(Database.class) public class Main { }",
                data + "@Table(\"accounts\") public record Account(@Id long id, @Unique String owner, long balance, @Version long version) { }",
                data + """
                public interface Accounts extends Repo<Account, Long> {
                    @Query("select * from accounts where owner = :owner") Optional<Account> byOwner(String owner);
                    @Query("select * from accounts where owner like :q order by id") List<Account> search(String q);
                    @Query("select * from accounts where :owner is null or owner = :owner order by id") List<Account> maybe(String owner);
                    @Query("update accounts set balance = balance + :amount where owner = :owner") int add(String owner, long amount);
                }
                """,
                data + """
                @Component public class Bank {
                    private final Accounts accounts;
                    private final Db db;
                    public Bank(Accounts accounts, Db db) { this.accounts = accounts; this.db = db; }
                    @Tx public void open(String owner) {
                        accounts.save(new Account(0, owner, 100, 0));
                        accounts.byOwner(owner).orElseThrow();
                    }
                    @Tx public void move(String from, String to, long amount) {
                        accounts.add(from, -amount);
                        accounts.add(to, amount);
                    }
                    /** A failed statement caught and ignored, then more work. */
                    @Tx public void carryOn(String taken, String fresh) {
                        try {
                            db.sql("insert into accounts (owner, balance, version) values (:o, 0, 1)").bind("o", taken).update();
                        } catch (DataException.Duplicate ignored) {
                        }
                        db.sql("insert into accounts (owner, balance, version) values (:o, 0, 1)").bind("o", fresh).update();
                    }
                    @Tx public long plain(String sql) { return db.sql(sql).one(Long.class); }
                    @Tx(timeout = "1s") public long quick(String sql) { return db.sql(sql).one(Long.class); }
                    @Tx(readOnly = true, timeout = "0s") public long report(String sql) { return db.sql(sql).one(Long.class); }
                    @Tx(timeout = "0s") public long both(String sql) { long n = plain(sql); quick(sql); return n; }
                    @Tx(readOnly = true) public void sneaky() { accounts.add("a", 1); }
                }
                """).expectSuccess();
    }

    private Container start(Compile c, String url, String... more) throws Exception {
        var builder = c.app("t.MainWiring").property("db.url", url).property("db.schema", "apply")
                .property("db.changes", c.out.resolve("changes").toString()).property("db.pending", c.out.resolve("pending.sql").toString());
        for (int i = 0; i < more.length; i += 2) builder.property(more[i], more[i + 1]);
        return builder.start();
    }

    private static Object call(Object target, String method, Object... args) throws Exception {
        for (var m : target.getClass().getMethods()) {
            if (!m.getName().equals(method) || m.getParameterCount() != args.length || m.isBridge()) continue;
            m.setAccessible(true);
            try {
                return m.invoke(target, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                if (e.getCause() instanceof Exception x) throw x;
                throw (Error) e.getCause();
            }
        }
        throw new NoSuchMethodException(method);
    }

    private static long total(Db db) { return db.sql(TOTAL).one(Long.class); }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void hostileValuesStayValues(String kind) throws Exception {
        Compile c = bank();
        try (Container app = start(c, url(kind))) {
            Object bank = app.get(c.type("t.Bank"));
            Object accounts = app.get(c.type("t.Accounts"));
            List<String> hostile = List.of("'; drop table accounts; --", "\" or 1=1 --", "a' or '1'='1", "\\'; select 1; --", ":owner", "?", "$$", "/*", "%", "x\u0001\uD83D\uDE00");
            for (String name : hostile) {
                call(bank, "open", name);
                var found = ((java.util.Optional<?>) call(accounts, "byOwner", name)).orElseThrow();
                assertEquals(name, call(found, "owner"));
            }
            assertEquals(hostile.size(), ((List<?>) call(accounts, "search", "%")).size());
            // an optional filter: passes the startup check, and a null really is null
            assertEquals(hostile.size(), ((List<?>) call(accounts, "maybe", new Object[] {null})).size());
            assertEquals(1, ((List<?>) call(accounts, "maybe", "%")).size());
            assertEquals(1000, new io.github.b077as.summer.core.PageRequest(1, Integer.MAX_VALUE).size());

            var duplicate = assertThrows(DataException.Duplicate.class, () -> call(bank, "open", "a' or '1'='1"));
            // H2's own message quotes the row
            if (!kind.equals("h2")) assertFalse(duplicate.getMessage().contains("'1'='1"), duplicate.getMessage());
            if (kind.equals("postgres")) assertFalse(duplicate.getCause().getMessage().contains("'1'='1"), duplicate.getCause().getMessage());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void manyTransactionsAtOnceLoseNothing(String kind) throws Exception {
        Compile c = bank();
        try (Container app = start(c, url(kind), "db.pool.size", "8", "db.pool.wait", "30s")) {
            Object bank = app.get(c.type("t.Bank"));
            Db db = app.get(Db.class);
            call(bank, "open", "a");
            call(bank, "open", "b");
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<Object>> all = new ArrayList<>();
                for (int i = 0; i < 400; i++) {
                    int n = i;
                    // always in one order, so that the databases cannot deadlock over the two rows
                    all.add(threads.submit(() -> call(bank, "move", "a", "b", n % 2 == 0 ? 3L : -3L)));
                    all.add(threads.submit(() -> call(bank, "open", "n" + n)));
                }
                for (var f : all) f.get();
            }
            assertEquals(100L * 402, total(db));
            assertEquals(402L, db.sql("select count(*) from accounts").one(Long.class));
            assertEquals(0, app.get(Pool.class).inUse());
        }
    }

    /** After a deadlock the database has rolled everything back. Who catches it and goes on must not keep the second half alone. */
    @ParameterizedTest @ValueSource(strings = {"h2", "postgres", "mysql", "mariadb"})
    void aDeadlockThatIsCaughtIsNotHalfKept(String kind) throws Exception {
        try (Pool pool = Pool.of(url(kind), "", "", 4)) {
            Db db = Db.of(pool);
            for (String t : List.of("dl_rows", "dl_log")) db.sql("drop table if exists " + t).update();
            db.sql("create table dl_rows (id int primary key, x int)").update();
            db.sql("create table dl_log (who int, half int)").update();
            db.sql("insert into dl_rows values (1, 0), (2, 0)").update();
            var both = new java.util.concurrent.CyclicBarrier(2);
            var caught = new java.util.concurrent.atomic.AtomicInteger();
            List<Thread> threads = new java.util.ArrayList<>();
            for (int i = 1; i <= 2; i++) {
                int me = i;
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        Transaction.run(() -> {
                            db.sql("insert into dl_log values (:me, 1)").bind("me", me).update();
                            db.sql("update dl_rows set x = x + 1 where id = :id").bind("id", me).update();
                            both.await(10, java.util.concurrent.TimeUnit.SECONDS);
                            try {
                                db.sql("update dl_rows set x = x + 1 where id = :id").bind("id", 3 - me).update();
                            } catch (DataException e) {
                                caught.incrementAndGet();
                            }
                            db.sql("insert into dl_log values (:me, 2)").bind("me", me).update();
                        });
                    } catch (DataException e) {
                        // the one that lost
                    }
                }));
            }
            for (Thread t : threads) t.join();
            assertEquals(1, caught.get());
            assertEquals(List.of(2L), db.sql("select count(*) from dl_log group by who").list(Long.class), "one whole transaction, and nothing of the other");
            assertEquals(0, pool.inUse());
            for (String t : List.of("dl_rows", "dl_log")) db.sql("drop table " + t).update();
        }
    }

    /**
     * At REPEATABLE READ, which is not what Summer sets but an application may, MariaDB since 11.6 refuses to write a row
     * that has changed since the transaction first read, and rolls all of it back.
     */
    @Test void aRowChangedSinceThatIsCaughtIsNotHalfKept() throws Exception {
        try (Pool pool = Pool.of(url("mariadb"), "", "", 4)) {
            Db db = Db.of(pool);
            for (String t : List.of("sn_rows", "sn_log")) db.sql("drop table if exists " + t).update();
            db.sql("create table sn_rows (id int primary key, x int)").update();
            db.sql("create table sn_log (half int)").update();
            db.sql("insert into sn_rows values (1, 0)").update();
            boolean strict = db.sql("select @@innodb_snapshot_isolation").one(Integer.class) == 1;
            var refused = new java.util.concurrent.atomic.AtomicBoolean();
            Transaction.Work work = () -> {
                db.sql("set transaction isolation level repeatable read").update();
                db.sql("insert into sn_log values (1)").update();
                db.sql("select x from sn_rows").one(Integer.class);     // what the transaction sees begins here
                Transaction.separately(() -> db.sql("update sn_rows set x = 1").update());
                try {
                    db.sql("update sn_rows set x = x + 1").update();
                } catch (DataException e) {
                    refused.set(true);
                }
                db.sql("insert into sn_log values (2)").update();
            };
            if (strict) assertThrows(DataException.class, () -> Transaction.run(work));
            else Transaction.run(work);
            assertEquals(strict, refused.get());
            assertEquals(strict ? 0L : 2L, db.sql("select count(*) from sn_log").one(Long.class), "all of it or nothing");
            assertEquals(0, pool.inUse());
            for (String t : List.of("sn_rows", "sn_log")) db.sql("drop table " + t).update();
        }
    }

    /** The same on SQLite, which rolls back when the file cannot grow, and when a statement says so. */
    @Test void aTransactionThatSqliteEndedKeepsNothing() throws Exception {
        try (Pool pool = Pool.of(url("sqlite"), "", "", 2)) {
            Db db = Db.of(pool);
            db.sql("create table t (x text unique)").update();
            db.sql("insert into t values ('there')").update();
            for (String failing : List.of("insert into t values (:x)", "insert or rollback into t values ('there')")) {
                String x = failing.contains(":x") ? "y".repeat(500_000) : null;
                var ended = assertThrows(DataException.class, () -> Transaction.run(() -> {
                    db.sql("pragma max_page_count = 30").list(Long.class);
                    db.sql("insert into t values ('first')").update();
                    assertThrows(DataException.class, () -> {
                        var sql = db.sql(failing);
                        (x == null ? sql : sql.bind("x", x)).update();
                    });
                    db.sql("insert into t values ('after')").update();
                }));
                assertTrue(ended.getMessage().contains("rolled back"), ended.getMessage());
                assertEquals(List.of("there"), db.sql("select x from t").list(String.class));
            }
            // one that fails and is still running goes on
            Transaction.run(() -> {
                assertThrows(DataException.Duplicate.class, () -> db.sql("insert into t values ('there')").update());
                db.sql("insert into t values ('after')").update();
            });
            assertEquals(2, db.sql("select count(*) from t").one(Long.class));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aFailureInTheMiddleIsNeverHalfKept(String kind) throws Exception {
        Compile c = bank();
        try (Container app = start(c, url(kind))) {
            Object bank = app.get(c.type("t.Bank"));
            Db db = app.get(Db.class);
            call(bank, "open", "a");
            try {
                call(bank, "carryOn", "a", "z");
                // where the database lets a transaction go on after a failed statement, all of the rest is there
                assertEquals(2L, db.sql("select count(*) from accounts").one(Long.class));
            } catch (DataException refused) {
                assertEquals("postgres", kind, refused.getMessage());
                assertEquals(1L, db.sql("select count(*) from accounts").one(Long.class));
            }
            if (kind.equals("postgres")) {
                assertThrows(DataException.class, () -> call(bank, "sneaky"));
                // a constraint that is only looked at on commit
                db.sql("create table parent (id int primary key)").update();
                db.sql("create table child (id int references parent deferrable initially deferred)").update();
                var failed = assertThrows(DataException.class, () -> Transaction.run(() -> db.sql("insert into child values (9)").update()));
                assertEquals("23503", failed.state());
            }
            assertEquals(100L, total(db));
            assertEquals(0, app.get(Pool.class).inUse());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void changeFilesAndInstancesStartingTogether(String kind) throws Exception {
        String url = url(kind);
        Compile c = bank();
        Files.createDirectories(c.out.resolve("changes"));
        String sql = kind.equals("postgres") ? """
                /* a function body has semicolons of its own */
                create function doubled(n int) returns int language plpgsql as $body$
                begin
                    n := n * 2; return n;
                end;
                $body$;
                insert into accounts (owner, balance, version) values ('seed; one', doubled(5), 1);
                """ : "insert into accounts (owner, balance, version) values ('seed; one', 10, 1);";
        Files.writeString(c.out.resolve("changes/0001-seed.sql"), sql);
        if (!kind.equals("h2") && !kind.equals("sqlite")) {
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> all = new ArrayList<>();
                for (int i = 0; i < 4; i++) {
                    all.add(threads.submit(() -> {
                        start(c, url).close();
                        return null;
                    }));
                }
                for (var f : all) f.get();
            }
        }
        try (Container app = start(c, url)) {
            Db db = app.get(Db.class);
            assertEquals(10L, total(db));
            assertTrue(db.sql("select count(*) from summer_changes").one(Long.class) == 1);
        }
    }

    /** What takes far longer than a second, but ends. */
    private static String slow(String kind) {
        return switch (kind) {
            case "h2" -> "system_range(1, 1000000) a, system_range(1, 1000) b where a.\"X\" + b.\"X\" < 0";
            case "sqlite" -> "(with recursive r(n) as (select 1 union all select n + 1 from r where n < 100000000) select n from r) x";
            case "postgres" -> "pg_sleep(10)";
            default -> "information_schema.columns a, information_schema.columns b, information_schema.columns c where a.ordinal_position + b.ordinal_position + c.ordinal_position < 0";
        };
    }

    private static void stopped(org.junit.jupiter.api.function.Executable statement) { stopped("db.query.timeout", statement); }

    private static void stopped(String by, org.junit.jupiter.api.function.Executable statement) { stopped(by, statement, 0); }

    private static void stopped(String by, org.junit.jupiter.api.function.Executable statement, long before) {
        long from = System.nanoTime();
        DataException e = assertThrows(DataException.class, statement);
        long ms = (System.nanoTime() - from) / 1_000_000;
        assertTrue(e.getMessage().contains(by + " is 1 s"), e.getMessage());
        assertTrue(ms >= 900 + before / 2 && ms < 5000 + 3 * before, ms + " ms");
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aQueryIsStoppedAtItsTimeLimit(String kind) throws Exception {
        Compile c = bank();
        try (Container app = start(c, url(kind), "db.query.timeout", "1s", "db.pool.size", "1")) {
            Object bank = app.get(c.type("t.Bank"));
            Db db = app.get(Db.class);
            call(bank, "open", "a");
            stopped(() -> db.sql("select count(*) from " + slow(kind)).one(Long.class));
            stopped(() -> db.sql("select count(*) from " + slow(kind)).each(Long.class, n -> { }));
            assertEquals(100L, total(db));

            // the connection goes to others (sessions, jobs) without the limit
            assertNoLimitLeft(app);

            // the time that the reader takes is not the query's
            int[] read = {0};
            db.sql("select owner from accounts union all select 'x' union all select 'y'").each(String.class, o -> {
                if (read[0]++ == 0) sleep(1500);
            });
            assertEquals(3, read[0]);

            // a write stopped in a transaction that goes on: all of the rest is kept, or nothing
            String insert = "insert into accounts (owner, balance, version) ";
            boolean kept;
            try {
                Transaction.run(() -> {
                    db.sql(insert + "values ('before', 0, 1)").update();
                    stopped(() -> db.sql(insert + "select 'slow', count(*), 1 from " + slow(kind)).update());
                    db.sql(insert + "values ('after', 0, 1)").update();
                });
                kept = true;
            } catch (DataException refused) {
                kept = false;
            }
            assertEquals(!kind.equals("sqlite") && !kind.equals("postgres"), kept);
            assertEquals(kept ? 3L : 1L, db.sql("select count(*) from accounts").one(Long.class));
            call(bank, "open", "b");
            assertEquals(0, app.get(Pool.class).inUse());
        }
    }

    private static final String TOTAL = "select coalesce(sum(balance), 0) from accounts";

    /** MySQL's driver hands out the same statement again for the same text. */
    private static void assertNoLimitLeft(Container app) throws Exception {
        try (Connection next = app.get(Pool.class).getConnection(); Statement s = next.createStatement(); var same = next.prepareStatement(TOTAL)) {
            assertEquals(0, s.getQueryTimeout());
            assertEquals(0, same.getQueryTimeout());
        }
    }

    /** A query that needs more than two seconds and then answers. {@code rand()}: H2 would give the same answer again without asking. */
    private static String long_(String kind, Object bank) throws Exception {
        if (kind.equals("postgres")) return "select count(*) from pg_sleep(2.2)";
        if (kind.equals("mysql") || kind.equals("mariadb")) return "select sleep(2.2)";
        for (long n = 1_000_000; ; n *= 2) {
            String sql = kind.equals("h2") ? "select count(*) from system_range(1, " + n + ") a where a.\"X\" % 7 = 8 or rand() < 0"
                    : "select count(*) from (with recursive r(n) as (select 1 union all select n + 1 from r where n < " + n + ") select n from r) x";
            long from = System.nanoTime();
            call(bank, "report", sql);
            if (System.nanoTime() - from > 2_200_000_000L) return sql;
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aTransactionCanHaveItsOwnTimeLimit(String kind) throws Exception {
        Compile c = bank();
        String slow = "select count(*) from " + slow(kind);
        try (Container app = start(c, url(kind), "db.query.timeout", "1s", "db.pool.size", "1")) {
            Object bank = app.get(c.type("t.Bank"));
            Db db = app.get(Db.class);
            String sql = long_(kind, bank);
            long from = System.nanoTime();
            long answer = (Long) call(bank, "report", sql);          // no limit, though the application has one
            assertTrue(System.nanoTime() - from > 1_200_000_000L);
            if (sql.contains("sleep(") && !kind.equals("postgres")) assertEquals(0L, answer, "sleep was interrupted");
            stopped(() -> call(bank, "plain", slow));
            stopped("@Tx(timeout)", () -> call(bank, "quick", slow));

            // inside another: after a statement with the limit, without it, and with it again
            Transaction.run(() -> {
                total(db);
                assertEquals(answer, call(bank, "report", sql));
                total(db);
            });
            // plain() has none of its own and takes that of both(); quick() keeps its own
            if (kind.equals("mysql") || kind.equals("mariadb")) assertEquals(0L, call(bank, "both", "select 0"));
            else stopped("@Tx(timeout)", () -> call(bank, "both", sql), 2200);
            stopped(() -> db.sql(slow).one(Long.class));
            assertNoLimitLeft(app);
            assertEquals(0, app.get(Pool.class).inUse());
        }
        try (Container app = start(c, url(kind), "db.pool.size", "1")) {
            Object bank = app.get(c.type("t.Bank"));
            stopped("@Tx(timeout)", () -> call(bank, "quick", slow));
            call(bank, "quick", TOTAL);
            assertNoLimitLeft(app);
        }
    }

    @org.junit.jupiter.api.Test
    void aTimeLimitThatIsNoneDoesNotCompile() throws Exception {
        for (String wrong : List.of("soon", "10", "PT-1S")) {
            Compile c = new Compile(dir.resolve("w" + System.nanoTime())).sources("t", "import io.github.b077as.summer.data.*; @App @Use(Database.class) public class Main { }",
                    "import io.github.b077as.summer.data.*; @Component public class Late { @Tx(timeout = \"" + wrong + "\") public void run() { } }");
            assertFalse(c.ok, wrong);
            assertTrue(c.errors().contains("@Tx(timeout): '" + wrong + "' is not a duration"), c.errors());
        }
    }

    @org.junit.jupiter.api.Test
    void aNegativeTimeLimitIsRefused() throws Exception {
        Compile c = bank();
        assertThrows(Exception.class, () -> start(c, url("h2"), "db.query.timeout", "PT-1S").close());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
