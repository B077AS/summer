package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;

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
    private String url;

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
                "boom", at.minusSeconds(1), null);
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

    @Test void aDuplicateInATransactionDoesNotSpoilIt() throws SQLException {
        JobStore store = store();
        JobRow row = new JobRow("n", "k", null, null, null, false, false, null, null, 0, 0, 0, null, null, null);
        assertTrue(store.insert(row));
        try (Connection c = new TestDb(url).getConnection()) {
            c.setAutoCommit(false);
            assertTrue(!store.on(c).insert(row));
            assertTrue(store.on(c).insert(new JobRow("n", "other", null, null, null, false, false, null, null, 0, 0, 0, null, null, null)));
            c.commit();
        }
        assertEquals(2, store.rows("n").size());
    }

    @Test void theMemoryStoreCannotJoinATransaction() {
        UnsupportedOperationException e = assertThrows(UnsupportedOperationException.class, () -> new MemoryJobStore().on(null));
        assertTrue(e.getMessage().contains("JdbcSchedule"));
    }
}
