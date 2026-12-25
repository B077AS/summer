package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole of {@link JobsTest} on SQLite, a file for each test, and a killed process. */
public class SqliteJobsTest extends ServerTests {
    public SqliteJobsTest() { super(null); }

    @Override @BeforeEach void needsAServer() { }

    @Override protected String url() {
        try {
            Path folder = Files.createDirectories(Path.of("target", "sqlite"));
            return "jdbc:sqlite:" + Files.createTempFile(folder, "jobs", ".db").toAbsolutePath();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** There is one writer: while a transaction is open the others wait, and go on when it ends. */
    @Override @Test void anOpenTransactionHoldsUpNothingElse() throws Exception {
        Probe probe = new Probe();
        Jobs jobs = start(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe), "--scheduler.poll=100ms");
        jobs.pause("close");
        probe.now("a", new Closure("a", 1));
        probe.now("b", new Closure("b", 1));
        jobs.resume("close");
        long end = System.nanoTime() + 5_000_000_000L;
        while (probe.seen.size() < 2 && System.nanoTime() < end) Thread.sleep(10);
        assertEquals(2, probe.seen.size());
        try (Connection c = new TestDb(url).getConnection()) {
            c.setAutoCommit(false);
            probe.with(c).at("c", jobs.now().plus(Duration.ofHours(1)), new Closure("c", 1));
            probe.with(c).now("d", new Closure("d", 1));
            Thread.sleep(500);
            assertEquals(2, probe.seen.size(), "not committed");
            c.commit();
        }
        end = System.nanoTime() + 5_000_000_000L;
        while (probe.seen.size() < 3 && System.nanoTime() < end) Thread.sleep(10);
        assertEquals("d", probe.seen.getLast().pem());
        assertEquals(Optional.of(JobState.WAITING), probe.state("c"));
    }

    /** Not run: whatever the transaction holds, there is one writer. */
    @Override void aTransactionWithManyDueJobsHoldsUpNothingElse() { }

    /** Not run either. */
    @Override void anOpenTransactionDoesNotHoldUpTheOthersUnderALock() { }

    /** Whoever has read in a transaction keeps others from writing until it ends: they wait, and nothing is lost. */
    @Override @Test void aTransactionThatBeganEarlierSeesTheJobsAsTheyAreNow() throws SQLException {
        Probe probe = new Probe();
        Jobs jobs = manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        probe.now("a", new Closure("a", 1));
        Thread other = new Thread(() -> jobs.advance(Duration.ZERO));
        try (Connection c = new TestDb(url).getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.executeQuery("SELECT COUNT(*) FROM summer_jobs").close();
            other.start();
            Thread.sleep(500);
            assertEquals(0, probe.seen.size(), "it waits");
            c.commit();
            other.join(10_000);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        assertEquals(1, probe.seen.size());
        assertEquals(Optional.empty(), probe.state("a"));
    }

    /** Reading first and then writing is refused at once if another is writing: the lock is taken before. */
    @Test void manyTransactionsScheduleJobsAtOnce() throws Exception {
        Probe probe = new Probe();
        Jobs jobs = manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        List<Future<?>> all = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 40; i++) {
                String key = "k" + i;
                all.add(threads.submit(() -> {
                    try (Connection c = new TestDb(url).getConnection()) {
                        c.setAutoCommit(false);
                        assertTrue(probe.with(c).now(key, new Closure(key, 1)));
                        c.commit();
                    }
                    return null;
                }));
            }
        }
        for (Future<?> one : all) one.get();
        jobs.advance(Duration.ZERO);
        assertEquals(40, probe.seen.size());
    }

    /** It cannot work, so it must end, and say what to do. */
    @Test void aJobScheduledBesideTheTransactionItIsCalledFromSaysSo() throws SQLException {
        Probe probe = new Probe();
        manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        try (Connection c = new TestDb(url).getConnection()) {
            c.setAutoCommit(false);
            probe.with(c).now("a", new Closure("a", 1));
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> probe.now("b", new Closure("b", 1)));
            assertTrue(e.getMessage().contains("use with(connection)"), e.getMessage());
            c.commit();
        }
        assertEquals(Optional.of(JobState.WAITING), probe.state("a"));
        assertTrue(probe.now("b", new Closure("b", 1)), "it goes on");
    }

    /** It is this machine's own. */
    @Override @Test void theDatabasesClockDecides() {
        assertTrue(Math.abs(store().now().toEpochMilli() - System.currentTimeMillis()) < 1000);
    }
}
