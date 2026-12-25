package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The whole of {@link JobsTest} on H2, and what only a database can do. */
public class H2JobsTest extends DatabaseTests {
    public H2JobsTest() { }

    @Override protected String url() { return TestDb.h2(); }

    /** H2 takes back all that the transaction did: whoever runs it must know, or would commit the rest alone. */
    @Test void aTransactionIsToldOfADeadlock() throws Exception {
        Probe probe = new Probe();
        Jobs jobs = manual(store(), r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe));
        Instant later = jobs.now().plus(Duration.ofDays(1));
        for (String key : List.of("a", "b")) probe.at(key, later, new Closure(key, 0));
        CyclicBarrier both = new CyclicBarrier(2);
        List<Exception> told = new CopyOnWriteArrayList<>();
        List<Throwable> thrown = new CopyOnWriteArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (List<String> keys : List.of(List.of("a", "b"), List.of("b", "a"))) {
            threads.add(Thread.ofPlatform().start(() -> FakeTransaction.commit(tx -> {
                probe.at(keys.getFirst(), later, new Closure("", 1));
                both.await();
                try {
                    probe.at(keys.getLast(), later, new Closure("", 1));
                } catch (IllegalStateException e) {
                    thrown.add(e.getCause());
                }
                told.addAll(tx.failures);
            })));
        }
        for (Thread thread : threads) thread.join();
        assertEquals(1, thrown.size());
        assertEquals("40001", ((SQLException) thrown.getFirst()).getSQLState());
        assertEquals(thrown, told);
    }

    /** As MySQL answers an INSERT that ends in a deadlock: the savepoint is gone too, and that is not what went wrong. */
    @Test void anInsertSaysWhyItFailed() {
        JobStore store = store();
        Connection broken = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (p, m, args) -> switch (m.getName()) {
            case "getAutoCommit" -> false;
            case "setSavepoint" -> Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Savepoint.class}, (p2, m2, args2) -> null);
            case "prepareStatement" -> throw new SQLException("Deadlock found", "40001");
            case "rollback" -> throw new SQLException("SAVEPOINT does not exist", "42000");
            default -> null;
        });
        JobRow row = new JobRow("n", "k", null, null, null, false, false, null, null, 0, 0, 0, null, null, null, null);
        assertEquals("Deadlock found", assertThrows(IllegalStateException.class, () -> store.on(broken).insert(row)).getCause().getMessage());
    }
}
