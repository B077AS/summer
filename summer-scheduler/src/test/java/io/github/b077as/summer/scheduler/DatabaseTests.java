package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class DatabaseTests extends JobsTest {
    String url;

    /** An empty database. */
    protected abstract String url();

    @Override protected JobStore store() {
        url = url();
        return new JdbcJobStore(new TestDb(url), true);
    }

    @Test void theRowReadsBackAsWritten() {
        JobStore store = store();
        Instant at = Instant.ofEpochMilli(1_800_000_000_123L);
        JobRow row = new JobRow("n", "k", at, "every 10m", "{\"x\":\"é\"}", true, false, "me", at.plusSeconds(1), 0, 3, 2,
                "boom", at.minusSeconds(1), null, at.plusSeconds(9));
        assertTrue(store.insert(row));
        assertTrue(!store.insert(row), "there already");
        assertEquals(Optional.of(row), store.read("n", "k"));
        assertTrue(store.replace(row));
        assertTrue(!store.replace(row), "that version is gone");
        assertTrue(!store.delete(row));
        assertTrue(store.delete(store.read("n", "k").orElseThrow()));
        assertTrue(Math.abs(Duration.between(Instant.now(), store.now()).toSeconds()) < 300);
    }

    @Test void aJobScheduledInATransactionExistsOnlyIfItCommits() throws SQLException {
        Probe probe = new Probe();
        Jobs jobs = manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        try (Connection c = new TestDb(url).getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            probe.with(c).at("a", jobs.now(), new Closure("a", 1));
            assertEquals(Optional.empty(), probe.state("a"), "not committed");
            c.rollback();
            jobs.advance(Duration.ZERO);
            assertEquals(List.of(), probe.seen);

            assertTrue(probe.with(c).now("b", new Closure("b", 1)));
            assertTrue(!probe.with(c).now("b", new Closure("b", 2)), "seen by the same transaction");
            probe.with(c).at("c", jobs.now(), new Closure("c", 1));
            assertTrue(probe.with(c).cancel("c"));
            s.execute("SELECT 1");   // the transaction is still usable
            c.commit();
        }
        jobs.advance(Duration.ofSeconds(1));
        assertEquals(List.of(new Closure("b", 1)), probe.seen);
    }

    /** Somebody reschedules a job that is due and takes long to commit: only that job waits for the outcome. */
    @Test void anOpenTransactionHoldsUpNothingElse() throws Exception {
        Probe probe = new Probe();
        Jobs jobs = start(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe), "--scheduler.poll=100ms");
        jobs.pause("close");
        probe.now("a", new Closure("a", 1));
        try (Connection c = new TestDb(url).getConnection()) {
            c.setAutoCommit(false);
            probe.with(c).at("a", jobs.now().plus(Duration.ofHours(1)), new Closure("a", 2));
            jobs.resume("close");
            for (int i = 0; i < 5; i++) {
                probe.now("b" + i, new Closure("b", i));
                long end = System.nanoTime() + 3_000_000_000L;
                while (probe.seen.size() <= i && System.nanoTime() < end) Thread.sleep(10);
                assertEquals(i + 1, probe.seen.size(), "the scheduler waits for the open transaction");
            }
            c.commit();
        }
        Thread.sleep(500);
        assertEquals(5, probe.seen.size(), "a was rescheduled, not run");
        assertEquals(Optional.of(JobState.WAITING), probe.state("a"));
    }

    /** The database's clock counts, not ours: here it is three hours ahead. */
    @Test void theDatabasesClockDecides() {
        store();
        DataSource ahead = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (p, m, args) -> {
            Connection real = new TestDb(url).getConnection();
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p2, m2, args2) -> {
                if (args2 != null && args2[0] instanceof String sql) {
                    args2[0] = sql.replace("SELECT CURRENT_TIMESTAMP", "SELECT CURRENT_TIMESTAMP + INTERVAL '3' HOUR")
                            .replace("UTC_TIMESTAMP(3)", "DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 3 HOUR)");
                }
                try {
                    return m2.invoke(real, args2);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        });
        Duration between = Duration.between(Instant.now(), new JdbcJobStore(ahead, true).now());
        assertTrue(Math.abs(between.toMinutes() - 180) <= 1, between.toString());
    }

    @Test void aDuplicateInATransactionDoesNotSpoilIt() throws SQLException {
        JobStore store = store();
        JobRow row = new JobRow("n", "k", null, null, null, false, false, null, null, 0, 0, 0, null, null, null, null);
        assertTrue(store.insert(row));
        try (Connection c = new TestDb(url).getConnection()) {
            c.setAutoCommit(false);
            assertTrue(!store.on(c).insert(row));
            assertTrue(store.on(c).insert(new JobRow("n", "other", null, null, null, false, false, null, null, 0, 0, 0, null, null, null, null)));
            c.commit();
        }
        assertEquals(2, store.rows("n").size());
    }

    /** Under an isolation that shows the past, as MySQL's default does, a job that has ended since is not still waiting. */
    @Test void aTransactionThatBeganEarlierSeesTheJobsAsTheyAreNow() throws SQLException {
        Probe probe = new Probe();
        Jobs jobs = manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        probe.now("a", new Closure("a", 1));
        try (Connection c = new TestDb(url).getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.executeQuery("SELECT COUNT(*) FROM summer_jobs").close();   // the view of a REPEATABLE READ transaction begins here
            jobs.advance(Duration.ZERO);
            assertEquals(1, probe.seen.size());
            assertTrue(probe.with(c).now("a", new Closure("a", 2)), "the first has ended");
            probe.now("b", new Closure("b", 1));
            assertTrue(!probe.with(c).now("b", new Closure("b", 2)), "this one waits");
            c.commit();
        }
        jobs.advance(Duration.ZERO);
        assertEquals(3, probe.seen.size());
    }

    @Test void aTableOfTheFirstVersionGainsTheNewColumnAndKeepsItsRows() throws SQLException {
        JobStore store = store();
        JobRow row = new JobRow("n", "k", null, null, "{}", false, false, null, null, 0, 0, 0, null, null, null, null);
        assertTrue(store.insert(row));
        try (Connection c = new TestDb(url).getConnection(); Statement s = c.createStatement()) {
            s.execute("ALTER TABLE summer_jobs DROP COLUMN planned");
        }
        assertTrue(assertThrows(IllegalStateException.class, () -> new JdbcJobStore(new TestDb(url), false)).getMessage().contains("ADD COLUMN planned"));
        assertEquals(List.of(row), new JdbcJobStore(new TestDb(url), true).rows("n"));
        assertEquals(List.of(row), new JdbcJobStore(new TestDb(url), false).rows("n"));
    }

    @Test void keysThatOnlyLookAlikeAreDifferent() {
        Probe probe = new Probe();
        manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        for (String key : new String[] {"a", "A", "a ", "à", "ß", "ss", "\ud83d\ude00", "\ud83d\ude01"}) {
            assertTrue(probe.now(key, new Closure(key, 1)), "'" + key + "'");
        }
    }

    /** Ours is 10 s. On H2 it is the connection's, and would have cut off the application's long queries. */
    @Test void theApplicationsQueriesDoNotGetOurTimeLimit() throws SQLException {
        JobStore store = store();
        assertTrue(store.insert(new JobRow("n", "k", null, null, null, false, false, null, null, 0, 0, 0, null, null, null, null)));
        assertEquals(1, store.rows("n").size());
        try (Connection c = new TestDb(url).getConnection(); Statement s = c.createStatement()) {
            assertEquals(0, s.getQueryTimeout());
        }
    }

    @Test void theMemoryStoreCannotJoinATransaction() {
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> new MemoryJobStore().on(null));
        assertTrue(e.getMessage().contains("JdbcSchedule"));
    }
}
