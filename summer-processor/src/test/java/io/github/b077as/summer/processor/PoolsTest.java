package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code db.pools.*}: several pools of one database, chosen by {@code @Tx(pool)} and {@code Db.on}. */
class PoolsTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.data.*; ";
    private static final String APP = IMPORTS + "@App @Use(Database.class) public class Main { }";

    /** Its methods run what the test gives them. */
    private static final String SHOP = IMPORTS + "@Component public class Shop implements java.util.function.BiConsumer<String, Runnable> {"
            + " @Tx(pool = \"documents\") public void issue(Runnable work) { work.run(); }"
            + " @Tx(pool = \"documents\", readOnly = true, timeout = \"20s\") void print(Runnable work) { work.run(); }"
            + " @Tx public void other(Runnable work) { work.run(); }"
            + " @Tx public void otherThenIssue(Runnable work) { issue(work); }"
            + " public void accept(String what, Runnable work) { switch (what) { case \"issue\" -> issue(work); case \"print\" -> print(work);"
            + " case \"otherThenIssue\" -> otherThenIssue(work); default -> other(work); } } }";

    private String url(String kind) {
        if (kind.equals("h2")) return "jdbc:h2:mem:p" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        if (kind.equals("sqlite")) return "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
        String real = TestDb.server(kind);
        Assumptions.assumeTrue(real != null, "no " + kind + " given");
        return real;
    }

    private Compile compile(String... sources) throws Exception {
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t", sources).expectSuccess();
    }

    @SuppressWarnings("unchecked")
    private static java.util.function.BiConsumer<String, Runnable> shop(Compile c, Container app) throws Exception {
        return (java.util.function.BiConsumer<String, Runnable>) app.get(c.type("t.Shop"));
    }

    private static void one(Db db) { assertEquals(1, db.sql("select 1").one(Integer.class)); }

    /** What the pools are for: all connections of one are taken, and the others do not notice. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aPoolUsedUpHoldsUpNobodyElse(String kind) throws Exception {
        Compile c = compile(APP, SHOP);
        try (Container app = c.app("t.MainWiring").property("db.url", url(kind)).property("db.pool.size", "1")
                .property("db.pool.wait", "300ms").property("db.pools.documents", "3").start();
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Db db = app.get(Db.class);
            Pool pool = app.get(Pool.class);
            var shop = shop(c, app);
            for (String full : List.of("print", "main")) {
                boolean documents = full.equals("print");
                int size = documents ? 3 : 1;
                CountDownLatch holding = new CountDownLatch(size);
                CountDownLatch end = new CountDownLatch(1);
                List<Future<?>> all = new ArrayList<>();
                Runnable hold = () -> {
                    one(db);
                    holding.countDown();
                    try {
                        end.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                };
                for (int i = 0; i < size; i++) {
                    all.add(threads.submit(() -> {
                        if (documents) shop.accept("print", hold);
                        else io.github.b077as.summer.data.Transaction.call(true, () -> { hold.run(); return null; });
                    }));
                }
                try {
                    assertTrue(holding.await(10, TimeUnit.SECONDS));
                    assertEquals(documents ? 3 : 0, pool.inUse("documents"));
                    assertEquals(size, pool.inUse());
                    Runnable use = () -> one(db);
                    Runnable inDocuments = () -> shop.accept("print", use);
                    (documents ? use : inDocuments).run();
                    DataException none = assertThrows(DataException.class, (documents ? inDocuments : use)::run);
                    assertTrue(none.getMessage().contains(documents ? "(db.pools.documents=3)" : "(db.pool.size=1)"), none.getMessage());
                } finally {
                    end.countDown();     // or a failure would hang
                }
                for (Future<?> f : all) f.get();
                assertEquals(0, pool.inUse());
            }
        }
    }

    /** One that joins is part of the transaction around it: it is undone with it, on the same connection. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void oneThatJoinsStaysWhereItIs(String kind) throws Exception {
        Compile c = compile(APP, SHOP);
        try (Container app = c.app("t.MainWiring").property("db.url", url(kind)).property("db.pools.documents", "2").start()) {
            Db db = app.get(Db.class);
            Pool pool = app.get(Pool.class);
            var shop = shop(c, app);
            db.sql("drop table if exists sale").update();
            db.sql("create table sale (id int)").update();
            assertThrows(IllegalStateException.class, () -> shop.accept("other", () -> {
                shop.accept("issue", () -> db.sql("insert into sale values (1)").update());     // the first statement is in here
                assertEquals(0, pool.inUse("documents"));
                assertEquals(1, pool.inUse());
                throw new IllegalStateException();
            }));
            assertEquals(0, db.sql("select count(*) from sale").one(Integer.class));
            shop.accept("otherThenIssue", () -> { one(db); assertEquals(0, pool.inUse("documents")); });
            shop.accept("issue", () -> {
                shop.accept("other", () -> db.sql("insert into sale values (2)").update());
                assertEquals(1, pool.inUse("documents"));
            });
            assertEquals(1, db.sql("select count(*) from sale").one(Integer.class));
            db.sql("drop table sale").update();
        }
    }

    @Test void severalTransactionsAndPlainStatementsOnOnePool() throws Exception {
        Compile c = compile(APP, SHOP);
        try (Container app = c.app("t.MainWiring").property("db.url", url("h2")).property("db.pools.documents", "2").start()) {
            Db db = app.get(Db.class);
            Pool pool = app.get(Pool.class);
            var shop = shop(c, app);
            int held = db.on("documents", () -> {
                shop.accept("other", () -> { one(db); assertEquals(1, pool.inUse("documents")); });
                assertEquals(0, pool.inUse());
                try (var raw = pool.getConnection()) {      // the login stores and any other user of the DataSource
                    assertFalse(raw.isClosed());
                    return pool.inUse("documents");
                }
            });
            assertEquals(1, held);
            shop.accept("other", () -> { one(db); assertEquals(0, pool.inUse("documents")); });
            java.io.IOException thrown = assertThrows(java.io.IOException.class, () -> db.on("documents", () -> { throw new java.io.IOException("x"); }));
            assertEquals("x", thrown.getMessage());
            assertTrue(assertThrows(IllegalArgumentException.class, () -> db.on("document", () -> one(db))).getMessage()
                    .contains("there is no pool \"document\": set db.pools.document"));
            assertThrows(IllegalArgumentException.class, () -> pool.inUse("document"));
        }
    }

    @Test void aPoolWithoutASizeStopsTheStart() throws Exception {
        Compile c = compile(APP, SHOP);
        String said = why(() -> c.app("t.MainWiring").property("db.url", url("h2")).start().close());
        assertTrue(said.contains("t.Shop.") && said.contains("there is no pool \"documents\": set db.pools.documents to how many"), said);
        String none = why(() -> c.app("t.MainWiring").property("db.url", url("h2")).property("db.pools.documents", "0").start().close());
        assertTrue(none.contains("db.pools.documents is at least 1"), none);
        String word = why(() -> c.app("t.MainWiring").property("db.url", url("h2")).property("db.pools.documents", "many").start().close());
        assertTrue(word.contains("db.pools.documents"), word);
    }

    private static String why(org.junit.jupiter.api.function.Executable start) {
        StringBuilder said = new StringBuilder();
        for (Throwable t = assertThrows(Exception.class, start); t != null; t = t.getCause()) said.append(t.getMessage()).append('\n');
        return said.toString();
    }

    /** A further database may have a pool of that name too, and has its usual one otherwise. */
    @Test void eachDatabaseHasItsOwnPools() throws Exception {
        Compile c = compile(IMPORTS + "@App @Use(Database.class) @Databases(\"blog\") public class Main { }", SHOP,
                IMPORTS + "@Component public class Both { public final Db blog; public final Pool blogPool; public Both(Db blog, Pool blogPool) { this.blog = blog; this.blogPool = blogPool; } }");
        for (boolean own : new boolean[] {true, false}) {
            var builder = c.app("t.MainWiring").property("db.url", url("h2")).property("db.blog.url", url("h2"));
            try (Container app = builder.property(own ? "db.blog.pools.documents" : "db.pools.documents", "2").start()) {
                Object both = app.get(c.type("t.Both"));
                Db blog = (Db) both.getClass().getField("blog").get(both);
                Pool pool = (Pool) both.getClass().getField("blogPool").get(both);
                shop(c, app).accept("issue", () -> {
                    one(blog);
                    assertEquals(1, pool.inUse());
                    if (own) assertEquals(1, pool.inUse("documents"));
                });
            }
        }
    }

    /** Writers from both pools at once: on SQLite they still take turns, elsewhere none gets more than its share. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void underLoadNothingIsLostAndNoPoolGrows(String kind) throws Exception {
        Compile c = compile(APP, SHOP);
        try (Container app = c.app("t.MainWiring").property("db.url", url(kind)).property("db.pool.size", "3")
                .property("db.pool.wait", "20s").property("db.pools.documents", "4").start()) {
            Db db = app.get(Db.class);
            Pool pool = app.get(Pool.class);
            var shop = shop(c, app);
            db.sql("drop table if exists sale").update();
            db.sql("create table sale (id int)").update();
            AtomicInteger most = new AtomicInteger();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> all = new ArrayList<>();
                for (int i = 0; i < 300; i++) {
                    int id = i;
                    all.add(threads.submit(() -> shop.accept(id % 2 == 0 ? "issue" : "other", () -> {
                        db.sql("insert into sale values (:id)").bind("id", id).update();
                        most.accumulateAndGet(pool.inUse("documents"), Math::max);
                        if (id % 3 == 0) io.github.b077as.summer.data.Transaction.afterCommit(() -> one(db));
                    })));
                }
                for (Future<?> f : all) f.get();
            }
            assertEquals(300, db.sql("select count(*) from sale").one(Integer.class));
            assertTrue(most.get() >= 1 && most.get() <= 4, "" + most);
            assertEquals(0, pool.inUse());
            db.sql("drop table sale").update();
        }
    }

    /** Jobs in a DataSource of their own cannot commit with this one: that is said, and not left to be found out. */
    @Test void jobsElsewhereCannotJoinButCanBeAskedAfter() {
        class Close extends io.github.b077as.summer.scheduler.OneShot<String> {
            @Override public void run(String data) { }
        }
        Close close = new Close();
        try (Pool here = Pool.of(url("h2"), "", "", 2); Pool there = Pool.of(url("h2"), "", "", 2)) {
            var foreign = (javax.sql.DataSource) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {javax.sql.DataSource.class},
                    (p, m, args) -> m.invoke(there, args));
            try (var _ = io.github.b077as.summer.scheduler.Jobs.builder().database(foreign).set("scheduler.manual", "true").oneShot("close", String.class, close).start()) {
                close.now("a", "x");
                io.github.b077as.summer.data.Transaction.run(() -> {
                    one(Db.of(here));
                    assertEquals(io.github.b077as.summer.scheduler.JobState.WAITING, close.state("a").orElseThrow());
                });
                String said = assertThrows(DataException.class, () -> io.github.b077as.summer.data.Transaction.run(() -> close.now("b", "x"))).getMessage();
                assertTrue(said.contains("not its own") && said.contains("Transaction.separately"), said);
                assertTrue(close.state("b").isEmpty());
                io.github.b077as.summer.data.Transaction.run(() -> io.github.b077as.summer.data.Transaction.afterCommit(() -> close.now("b", "x")));
                assertTrue(close.state("b").isPresent());
            }
        }
    }

    /** MySQL's driver cannot; it says so in words of its own that nobody would understand. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void schedulingForEachRowThatIsRead(String kind) {
        class Close extends io.github.b077as.summer.scheduler.OneShot<String> {
            @Override public void run(String data) { }
        }
        Close close = new Close();
        try (Pool pool = Pool.of(url(kind), "", "", 2)) {
            Db db = Db.of(pool);
            db.sql("drop table if exists summer_jobs").update();
            try (var _ = io.github.b077as.summer.scheduler.Jobs.builder().database(pool).set("scheduler.manual", "true").oneShot("close", String.class, close).start()) {
                Runnable all = () -> io.github.b077as.summer.data.Transaction.run(() ->
                        db.sql("select 1 union all select 2 union all select 3").each(Integer.class, i -> close.now(i, "x")));
                if (kind.equals("mysql")) {
                    String said = assertThrows(DataException.class, all::run).getMessage();
                    assertTrue(said.contains("while each(...) is reading"), said);
                    assertTrue(close.state(1).isEmpty());
                } else {
                    all.run();
                    for (int i = 1; i <= 3; i++) assertTrue(close.state(i).isPresent(), "" + i);
                }
            }
            db.sql("drop table summer_jobs").update();
        }
    }

    /** What the server shows as the name of a connection. */
    @Test void postgresqlShowsWhichPoolItIs() throws Exception {
        try (Pool pool = new Pool(url("postgres"), "", "", 1, java.time.Duration.ofSeconds(5), java.time.Duration.ofMinutes(1), java.util.Map.of("documents", 1))) {
            Db db = Db.of(pool);
            assertEquals("documents", db.on("documents", () -> db.sql("select current_setting('application_name')").one(String.class)));
        }
    }
}
