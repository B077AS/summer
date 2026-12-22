package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.data.Transaction;
import org.junit.jupiter.api.Assumptions;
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

    private static long total(Db db) { return db.sql("select coalesce(sum(balance), 0) from accounts").one(Long.class); }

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
}
