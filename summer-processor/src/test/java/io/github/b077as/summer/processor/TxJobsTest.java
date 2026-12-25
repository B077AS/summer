package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.data.DataException;
import io.github.b077as.summer.data.Db;
import io.github.b077as.summer.data.Pool;
import io.github.b077as.summer.data.Transaction;
import io.github.b077as.summer.mail.Mail;
import io.github.b077as.summer.mail.Mailer;
import io.github.b077as.summer.mail.Outbox;
import io.github.b077as.summer.scheduler.JobState;
import io.github.b077as.summer.scheduler.OneShot;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A job scheduled inside a {@code @Tx} is part of it: it exists if the transaction commits, and never otherwise. */
class TxJobsTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.data.*; import io.github.b077as.summer.scheduler.*; import io.github.b077as.summer.mail.*; ";

    /** Runs what the test gives it, in the kind of transaction asked for. */
    private static final String SHOP = IMPORTS + "@Component public class Shop implements java.util.function.BiConsumer<String, Runnable> {"
            + " @Tx public void tx(Runnable work) { work.run(); }"
            + " @Tx public void nested(Runnable work) { tx(work); }"
            + " @Tx(readOnly = true) public void read(Runnable work) { work.run(); }"
            + " @Tx(pool = \"documents\") public void documents(Runnable work) { work.run(); }"
            + " public void accept(String how, Runnable work) { switch (how) { case \"tx\" -> tx(work); case \"nested\" -> nested(work);"
            + " case \"read\" -> read(work); case \"documents\" -> documents(work); default -> throw new IllegalArgumentException(how); } } }";

    private static String job(String name, String transaction) {
        return IMPORTS + "@Component @Job(\"" + name.toLowerCase(java.util.Locale.ROOT) + "\") public class " + name + " extends OneShot<String>"
                + " implements java.util.function.Consumer<java.util.function.Consumer<String>> {"
                + " private volatile java.util.function.Consumer<String> work = d -> { };"
                + " public void accept(java.util.function.Consumer<String> work) { this.work = work; }"
                + " " + transaction + " public void run(String data) { work.accept(data); } }";
    }

    private Compile compile(boolean memory) throws Exception {
        return new Compile(dir.resolve("c" + System.nanoTime())).sources("t",
                IMPORTS + "@App @Use({Database.class, Scheduler.class, Outbox.class}) public class Main { }",
                SHOP, job("Mark", ""), job("Again", "@Tx")).expectSuccess();
    }

    private String url(String kind) throws Exception {
        String url = switch (kind) {
            case "memory", "h2" -> "jdbc:h2:mem:j" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
            case "sqlite" -> "jdbc:sqlite:" + dir.resolve(System.nanoTime() + ".db");
            default -> TestDb.server(kind);
        };
        Assumptions.assumeTrue(url != null, "no " + kind + " given");
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS summer_jobs");
            s.execute("DROP TABLE IF EXISTS sale");
        }
        return url;
    }

    /** One started application and its parts. */
    private final class Running implements AutoCloseable {
        final Container app;
        final Db db;
        final Pool pool;
        final BiConsumer<String, Runnable> shop;
        final OneShot<String> mark;
        final OneShot<String> again;
        final List<String> seen = new CopyOnWriteArrayList<>();

        @SuppressWarnings("unchecked")
        Running(String kind, Compile c, String... properties) throws Exception {
            Summer.Builder builder = c.app("t.MainWiring").property("db.url", url(kind)).property("db.pools.documents", "2").property("scheduler.store", kind.equals("memory") ? "memory" : "database")
                    .property("mail.capture", "true").property("mail.from", "app@example.com");
            List<String> given = new ArrayList<>(List.of(properties));
            if (!given.contains("scheduler.poll")) given.addAll(List.of("scheduler.poll", "1h"));     // so that only being woken starts a job in time
            for (int i = 0; i < given.size(); i += 2) builder.property(given.get(i), given.get(i + 1));
            app = builder.start();
            db = app.get(Db.class);
            pool = app.get(Pool.class);
            shop = (BiConsumer<String, Runnable>) app.get(c.type("t.Shop"));
            mark = (OneShot<String>) app.get(c.type("t.Mark"));
            again = (OneShot<String>) app.get(c.type("t.Again"));
            work(mark, seen::add);
            db.sql("create table sale (id varchar(50) primary key, done int not null)").update();
        }

        @SuppressWarnings("unchecked")
        void work(OneShot<String> job, Consumer<String> work) { ((Consumer<Consumer<String>>) job).accept(work); }

        void sale(String id) { db.sql("insert into sale (id, done) values (:id, 0)").bind("id", id).update(); }

        int sales() { return db.sql("select count(*) from sale").one(Integer.class); }

        void waitFor(String what, BooleanSupplier done) throws InterruptedException {
            long end = System.nanoTime() + 10_000_000_000L;
            while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
            assertTrue(done.getAsBoolean(), what + "; ran: " + seen);
        }

        void gone(String key) throws InterruptedException { waitFor(key + " has ended", () -> mark.state(key).isEmpty()); }

        @Override public void close() { app.close(); }
    }

    private Running start(String kind, String... properties) throws Exception { return new Running(kind, compile(kind.equals("memory")), properties); }

    private static final class Undo extends RuntimeException {
        private static final long serialVersionUID = 1;
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String said(Throwable e) {
        StringBuilder all = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) all.append(t.getMessage()).append('\n');
        return all.toString();
    }

    /** The database has taken back all of it, the first job and the sale too: catching the error must not keep what came after. */
    @ParameterizedTest @ValueSource(strings = {"h2", "postgres", "mysql", "mariadb"})
    void aDeadlockWhileSchedulingIsNotHalfKept(String kind) throws Exception {
        try (Running r = new Running(kind, compile(false))) {
            Instant later = Instant.now().plus(Duration.ofDays(1));
            for (String key : List.of("a", "b")) r.mark.at(key, later, "");
            var both = new java.util.concurrent.CyclicBarrier(2);
            var caught = new java.util.concurrent.atomic.AtomicInteger();
            List<Thread> threads = new ArrayList<>();
            for (List<String> keys : List.of(List.of("a", "b"), List.of("b", "a"))) {
                String me = keys.getFirst();
                threads.add(Thread.startVirtualThread(() -> {
                    try {
                        r.shop.accept("tx", () -> {
                            r.sale(me + "1");
                            r.mark.at(me, later, "changed");
                            try {
                                both.await(10, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new IllegalStateException(e);
                            }
                            try {
                                r.mark.at(keys.getLast(), later, "changed");
                            } catch (IllegalStateException e) {
                                caught.incrementAndGet();
                            }
                            r.sale(me + "2");
                        });
                    } catch (DataException e) {
                        // the one that lost
                    }
                }));
            }
            for (Thread t : threads) t.join();
            assertEquals(1, caught.get());
            assertEquals(List.of(2L), r.db.sql("select count(*) from sale group by substring(id, 1, 1)").list(Long.class), "one whole transaction, and nothing of the other");
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void theRowAndTheJobAreBothThereOrNeither(String kind) throws Exception {
        try (Running r = start(kind)) {
            Runnable sell = () -> {
                r.sale("1");
                assertTrue(r.mark.now("now", "now"));
                assertFalse(r.mark.now("now", "twice"), "the transaction sees what it scheduled");
                r.mark.at("due", Instant.now().minusSeconds(60), "due");
                r.mark.repeat("hourly", "every 1h", "hourly");
                r.mark.in("later", Duration.ofHours(1), "later");
                assertEquals(Optional.of(JobState.WAITING), r.mark.state("later"));
                pause(400);
                assertEquals(List.of(), r.seen, "before the commit");
            };
            assertThrows(Undo.class, () -> r.shop.accept("tx", () -> { sell.run(); throw new Undo(); }));
            pause(300);
            assertEquals(List.of(), r.seen);
            for (String key : List.of("now", "due", "hourly", "later")) assertEquals(Optional.empty(), r.mark.state(key), key);
            assertEquals(0, r.sales());

            r.shop.accept("tx", sell);
            r.waitFor("all three run at once after the commit", () -> r.seen.size() >= 3);
            assertEquals(Set.of("now", "due", "hourly"), new HashSet<>(r.seen));
            assertEquals(1, r.sales());

            assertThrows(Undo.class, () -> r.shop.accept("tx", () -> {
                assertTrue(r.mark.cancel("later"));
                assertEquals(Optional.empty(), r.mark.state("later"));
                throw new Undo();
            }));
            assertEquals(Optional.of(JobState.WAITING), r.mark.state("later"), "the cancelling was undone");
            r.shop.accept("tx", () -> assertTrue(r.mark.cancel("later")));
            assertEquals(Optional.empty(), r.mark.state("later"));

            // moved and moved back: what was there before stays
            r.mark.in("moved", Duration.ofHours(1), "old");
            assertThrows(Undo.class, () -> r.shop.accept("tx", () -> { r.mark.at("moved", Instant.EPOCH, "new"); throw new Undo(); }));
            pause(200);
            assertFalse(r.seen.contains("new"));
            assertEquals(Optional.of(JobState.WAITING), r.mark.state("moved"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void outsideATransactionNothingChanges(String kind) throws Exception {
        try (Running r = start(kind)) {
            assertTrue(r.mark.now("a", "a"));
            r.waitFor("a runs", () -> r.seen.contains("a"));
            r.mark.in("b", Duration.ofMillis(200), "b");
            r.waitFor("b runs", () -> r.seen.contains("b"));
            r.mark.in("c", Duration.ofHours(1), "c");
            assertTrue(r.mark.cancel("c"));
            assertEquals(Optional.empty(), r.mark.state("c"));
        }
    }

    /** A run that is itself a transaction. */
    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aJobMaySchedule(String kind) throws Exception {
        try (Running r = start(kind)) {
            List<String> runs = new CopyOnWriteArrayList<>();
            r.work(r.again, data -> {
                runs.add(data);
                r.sale(data);
                r.again.in("k", Duration.ofHours(1), "next");
                if (data.equals("bad")) {
                    r.mark.now("never", "never");
                    throw new Undo();
                }
                r.mark.now("after", "after " + data);
            });
            r.again.now("k", "good");
            r.waitFor("the job it scheduled runs", () -> r.seen.contains("after good"));
            r.waitFor("its own next run waits", () -> r.again.state("k").equals(Optional.of(JobState.WAITING)));
            assertEquals(1, r.sales());

            r.again.at("k", Instant.now(), "bad");
            r.waitFor("it failed, as any job does", () -> r.again.state("k").equals(Optional.of(JobState.FAILED)));
            pause(200);
            assertEquals(List.of("good", "bad"), runs);
            assertEquals(1, r.sales());
            assertEquals(Optional.empty(), r.mark.state("never"));
            assertFalse(r.seen.contains("never"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void separatelyStaysWhateverHappens(String kind) throws Exception {
        try (Running r = start(kind, "db.pool.wait", "1s")) {
            Runnable failing = () -> {
                r.sale("1");
                Transaction.separately(() -> r.mark.now("kept", "kept"));
                throw new Undo();
            };
            if (kind.equals("sqlite")) {
                String said = said(assertThrows(DataException.class, () -> r.shop.accept("tx", failing)));
                assertTrue(said.contains("SQLite has one writer") && said.contains("Transaction.separately"), said);
            } else {
                assertThrows(Undo.class, () -> r.shop.accept("tx", failing));
                r.waitFor("kept runs", () -> r.seen.contains("kept"));
            }
            assertEquals(0, r.sales());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void oneInsideAnotherIsOne(String kind) throws Exception {
        try (Running r = start(kind)) {
            r.shop.accept("nested", () -> { r.sale("1"); r.mark.now("a", "a"); });
            r.waitFor("a runs", () -> r.seen.contains("a"));

            assertThrows(DataException.class, () -> r.shop.accept("tx", () -> {
                r.sale("2");
                r.mark.now("outer", "outer");
                try {
                    r.shop.accept("tx", () -> { r.mark.now("inner", "inner"); throw new Undo(); });
                } catch (Undo caught) {
                    // nothing of this may be kept all the same
                }
            }));
            pause(300);
            assertEquals(List.of("a"), r.seen);
            assertEquals(1, r.sales());
            assertEquals(Optional.empty(), r.mark.state("outer"));
            assertEquals(Optional.empty(), r.mark.state("inner"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void oneThatOnlyReadsRefuses(String kind) throws Exception {
        try (Running r = start(kind)) {
            r.mark.in("a", Duration.ofHours(1), "a");
            r.shop.accept("read", () -> assertEquals(Optional.of(JobState.WAITING), r.mark.state("a")));
            for (Runnable write : List.<Runnable>of(() -> r.mark.now("b", "b"), () -> r.mark.cancel("a"), () -> r.mark.repeat("b", "every 1h", "b"))) {
                String said = said(assertThrows(DataException.class, () -> r.shop.accept("read", write)));
                assertTrue(said.contains("this transaction is read-only (@Tx(readOnly = true))"), said);
            }
            assertEquals(Optional.of(JobState.WAITING), r.mark.state("a"));
            assertEquals(Optional.empty(), r.mark.state("b"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aTransactionOfAnotherDatabaseRefuses(String kind) throws Exception {
        Compile both = new Compile(dir.resolve("both")).sources("t",
                IMPORTS + "@App @Use({Database.class, Scheduler.class, Outbox.class}) @Databases(\"blog\") public class Main { }",
                SHOP, job("Mark", ""), job("Again", "@Tx"),
                IMPORTS + "@Component public class Blog implements java.util.function.Supplier<Db> { private final Db blog; public Blog(Db blog) { this.blog = blog; } public Db get() { return blog; } }").expectSuccess();
        try (Running r = new Running(kind, both, "db.blog.url", "jdbc:h2:mem:b" + System.nanoTime() + ";DB_CLOSE_DELAY=-1")) {
            Db blog = (Db) both.value(r.app, "t.Blog");
            blog.sql("create table post (id int)").update();
            Runnable post = () -> blog.sql("insert into post values (1)").update();
            Runnable schedule = () -> r.mark.now("a", "a");
            for (List<Runnable> order : List.of(List.of(post, schedule), List.of(schedule, post))) {
                String said = said(assertThrows(DataException.class, () -> r.shop.accept("tx", () -> order.forEach(Runnable::run))));
                assertTrue(said.contains("a transaction writes to one database"), said);
                pause(200);
                assertEquals(List.of(), r.seen);
                assertEquals(0, blog.sql("select count(*) from post").one(Integer.class));
            }
        }
    }

    /** With {@code scheduler.store=blog} it is the other way round. */
    @Test void jobsInAnotherDatabaseJoinItsTransactions() throws Exception {
        Compile both = new Compile(dir.resolve("other")).sources("t",
                IMPORTS + "@App @Use({Database.class, Scheduler.class, Outbox.class}) @Databases(\"blog\") public class Main { }",
                SHOP, job("Mark", ""), job("Again", "@Tx"),
                IMPORTS + "@Component public class Blog implements java.util.function.Supplier<Db> { private final Db blog; public Blog(Db blog) { this.blog = blog; } public Db get() { return blog; } }").expectSuccess();
        try (Running r = new Running("h2", both, "db.blog.url", "jdbc:h2:mem:b" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "scheduler.store", "blog")) {
            Db blog = (Db) both.value(r.app, "t.Blog");
            blog.sql("create table post (id int)").update();
            assertThrows(RuntimeException.class, () -> r.shop.accept("tx", () -> {
                blog.sql("insert into post values (1)").update();
                r.mark.now("lost", "lost");
                throw new IllegalStateException("undone");
            }));
            r.shop.accept("tx", () -> {
                blog.sql("insert into post values (2)").update();
                r.mark.now("kept", "kept");
            });
            r.waitFor("the job runs", () -> r.seen.contains("kept"));
            assertEquals(List.of("kept"), r.seen);
            assertEquals(1, blog.sql("select count(*) from post").one(Integer.class));
            String said = said(assertThrows(DataException.class, () -> r.shop.accept("tx", () -> {
                r.sale("x");
                r.mark.now("a", "a");
            })));
            assertTrue(said.contains("a transaction writes to one database"), said);
        }
    }

    /** With a single connection, a second one would never come. */
    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void itTakesNoSecondConnection(String kind) throws Exception {
        try (Running r = start(kind, "db.pool.size", "1", "db.pools.documents", "1", "db.pool.wait", "2s")) {
            for (String how : List.of("tx", "documents")) {
                r.shop.accept(how, () -> {
                    r.sale(how);
                    assertTrue(r.mark.now(how, how));
                    if (how.equals("documents")) assertEquals(1, r.pool.inUse("documents"));
                });
                r.waitFor(how + " runs", () -> r.seen.contains(how));
                r.gone(how);
            }
            assertEquals(2, r.sales());
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "postgres", "mysql", "mariadb"})
    void anOpenTransactionHoldsUpNoOtherJob(String kind) throws Exception {
        try (Running r = start(kind); var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            r.mark.in("held", Duration.ofHours(1), "held");
            CountDownLatch moved = new CountDownLatch(1);
            CountDownLatch end = new CountDownLatch(1);
            Future<?> open = threads.submit(() -> r.shop.accept("tx", () -> {
                r.mark.at("held", Instant.now(), "moved");
                r.mark.now("new", "new");
                moved.countDown();
                try {
                    assertTrue(end.await(30, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            try {
                assertTrue(moved.await(10, TimeUnit.SECONDS));
                for (int i = 0; i < 5; i++) {
                    String id = "x" + i;
                    r.mark.now(id, id);
                    r.waitFor(id + " runs meanwhile", () -> r.seen.contains(id));
                }
                assertEquals(5, r.seen.size());
            } finally {
                end.countDown();
            }
            open.get(10, TimeUnit.SECONDS);
            r.waitFor("those of the transaction run after it", () -> r.seen.containsAll(List.of("moved", "new")));
        }
    }

    /** {@code scheduler.pool}: neither can take the connections of the other. */
    @ParameterizedTest @ValueSource(strings = {"h2", "sqlite", "postgres", "mysql", "mariadb"})
    void aPoolForTheScheduler(String kind) throws Exception {
        try (Running r = start(kind, "scheduler.pool", "jobs", "db.pools.jobs", "2", "db.pool.size", "2", "db.pool.wait", "1s", "scheduler.poll", "500ms")) {
            // the application's are all taken
            List<Connection> taken = new ArrayList<>();
            try {
                for (int i = 0; i < 2; i++) taken.add(r.pool.getConnection());
                r.shop.accept("documents", () -> r.mark.now("a", "a"));
                r.waitFor("a runs although the main pool is empty", () -> r.seen.contains("a"));
            } finally {
                for (Connection c : taken) c.close();
            }
            taken.clear();
            r.gone("a");
            // the scheduler's are all taken
            try {
                long end = System.nanoTime() + 10_000_000_000L;
                while (taken.size() < 2 && System.nanoTime() < end) taken.add(r.pool.named("jobs").getConnection());
                r.mark.now("b", "b");
                r.shop.accept("tx", () -> r.mark.now("c", "c"));
                pause(200);
                assertFalse(r.seen.contains("b") || r.seen.contains("c"), "" + r.seen);
            } finally {
                for (Connection c : taken) c.close();
            }
            r.waitFor("both run when it has connections again", () -> r.seen.containsAll(List.of("b", "c")));
        }
    }

    @Test void anUnknownPoolStopsTheStart() throws Exception {
        String said = said(assertThrows(Exception.class, () -> start("h2", "scheduler.pool", "jobz").close()));
        assertTrue(said.contains("jobz") && said.contains("db.pools.jobz"), said);
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void mailGoesOutOnlyIfItCommits(String kind) throws Exception {
        try (Running r = start(kind)) {
            Outbox outbox = r.app.get(Outbox.class);
            Mailer mailer = r.app.get(Mailer.class);
            assertThrows(Undo.class, () -> r.shop.accept("tx", () -> {
                r.sale("1");
                outbox.send(Mail.to("ann@example.com").subject("no").text("never"));
                throw new Undo();
            }));
            r.shop.accept("tx", () -> {
                r.sale("1");
                outbox.send(Mail.to("ann@example.com").subject("yes").text("bought"));
                pause(300);
                assertEquals(0, mailer.sent().size(), "before the commit");
            });
            r.waitFor("the mail goes out", () -> !mailer.sent().isEmpty());
            pause(200);
            assertEquals(1, mailer.sent().size());
            assertTrue(mailer.sent().getFirst().raw().contains("bought"));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"memory", "h2", "sqlite", "postgres", "mysql", "mariadb"})
    void underLoadExactlyTheCommittedOnesRun(String kind) throws Exception {
        try (Running r = start(kind, "db.pool.wait", "30s", "scheduler.poll", "1s")) {
            Set<String> ran = java.util.concurrent.ConcurrentHashMap.newKeySet();
            r.work(r.mark, id -> {
                ran.add(id);
                r.db.sql("update sale set done = done + 1 where id = :id").bind("id", id).update();
            });
            Set<String> committed = new HashSet<>();
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> all = new ArrayList<>();
                for (int i = 0; i < 200; i++) {
                    String id = "s" + i;
                    boolean fails = i % 3 == 0;
                    if (!fails) committed.add(id);
                    all.add(threads.submit(() -> {
                        try {
                            r.shop.accept(Integer.parseInt(id.substring(1)) % 2 == 0 ? "tx" : "documents", () -> {
                                r.sale(id);
                                r.mark.now(id, id);
                                if (fails) throw new Undo();
                            });
                        } catch (Undo expected) {
                            assertTrue(fails);
                        }
                    }));
                }
                for (Future<?> f : all) f.get(60, TimeUnit.SECONDS);
            }
            long end = System.nanoTime() + 60_000_000_000L;
            while (r.db.sql("select count(*) from sale where done > 0").one(Integer.class) < committed.size() && System.nanoTime() < end) Thread.sleep(50);
            assertEquals(committed.size(), r.sales());
            assertEquals(committed.size(), r.db.sql("select count(*) from sale where done > 0").one(Integer.class));
            assertEquals(committed, ran);
        }
    }
}
