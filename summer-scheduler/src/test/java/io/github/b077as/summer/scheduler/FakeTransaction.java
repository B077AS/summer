package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.CurrentTransaction;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** A transaction as {@code summer-data} runs one, which this module does not know. */
final class FakeTransaction extends CurrentTransaction {
    interface Work {
        void run(FakeTransaction tx) throws Exception;
    }

    static final class Undone extends RuntimeException {
        private static final long serialVersionUID = 1;
    }

    private final boolean readOnly;
    private final List<Runnable> after = new ArrayList<>();
    private final Map<Object, Object> parts = new IdentityHashMap<>();
    private Connection connection;
    private boolean byHand;
    final List<Exception> failures = new ArrayList<>();
    /** What the scheduler gave as the place it writes to. */
    Object source;

    private FakeTransaction(boolean readOnly) { this.readOnly = readOnly; }

    static void commit(Work work) { run(new FakeTransaction(false), work); }

    static void readOnly(Work work) { run(new FakeTransaction(true), work); }

    /** Does the work and takes it back. */
    static void rollback(Work work) {
        try {
            commit(tx -> {
                work.run(tx);
                throw new Undone();
            });
        } catch (Undone expected) {
            return;
        }
        throw new AssertionError("committed");
    }

    private static void run(FakeTransaction tx, Work work) {
        boolean done = false;
        try {
            tx.during(() -> {
                work.run(tx);
                return null;
            });
            tx.end(true);
            done = true;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            if (!done) tx.end(false);
        }
        tx.after.forEach(Runnable::run);    // the transaction around this one, if any, is the current one again
    }

    private void end(boolean commit) {
        if (connection == null) return;
        try (Connection c = connection) {
            if (byHand) execute(c, commit ? "commit" : "rollback");
            else if (commit) c.commit();
            else c.rollback();
            if (!byHand) c.setAutoCommit(true);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        connection = null;
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @Override public <C> C with(Object source, Class<C> type, String what, boolean writes) {
        if (readOnly && writes) throw new IllegalStateException("read-only: " + what);
        this.source = source;
        try {
            if (connection == null) {
                connection = ((DataSource) source).getConnection();
                byHand = connection.getMetaData().getDatabaseProductName().equals("SQLite");
                if (byHand) execute(connection, readOnly ? "begin" : "begin immediate");
                else connection.setAutoCommit(false);
            }
            return type.cast(connection);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override public void failed(Object source, Exception error) { failures.add(error); }

    @Override public void onCommit(Runnable action) { after.add(action); }

    @Override public <T> T part(Object owner, Class<T> type, Supplier<T> first) { return type.cast(parts.computeIfAbsent(owner, o -> first.get())); }
}
