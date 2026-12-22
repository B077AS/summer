package io.github.b077as.summer.data;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * One transaction for everything {@link Db} and repositories do inside it. Any exception rolls it back. One started inside
 * another joins it. It belongs to the thread that started it. Code that asks the {@code DataSource} for a connection itself
 * is not part of it.
 */
public final class Transaction {
    private static final System.Logger LOG = System.getLogger(Transaction.class.getName());
    private static final ScopedValue<Context> CURRENT = ScopedValue.newInstance();

    /** Work that may throw. */
    @FunctionalInterface
    public interface Work {
        void run() throws Exception;
    }

    private static final class Context {
        final boolean readOnly;
        final Thread owner = Thread.currentThread();
        final Map<Pool, Connection> connections = new LinkedHashMap<>(2);
        final List<Runnable> afterCommit = new ArrayList<>(0);
        boolean doomed;

        Context(boolean readOnly) { this.readOnly = readOnly; }
    }

    private Transaction() { }

    public static boolean active() { return CURRENT.isBound() && CURRENT.get() != null; }

    public static void run(Work work) {
        call(false, () -> {
            work.run();
            return null;
        });
    }

    /** A transaction of its own, committed or rolled back whatever happens to the one around it. */
    public static <T> T separately(Callable<T> work) { return begin(false, work); }

    /** For generated code and for work that returns a value. */
    public static <T> T call(boolean readOnly, Callable<T> work) {
        Context around = CURRENT.isBound() ? CURRENT.get() : null;
        if (around == null) return begin(readOnly, work);
        try {
            return work.call();
        } catch (Throwable e) {
            around.doomed = true;       // even if the caller catches it, nothing of this may be kept
            throw Transaction.<RuntimeException>unchecked(e);
        }
    }

    /** Runs once the transaction has committed, at once if there is none. For e-mails and messages. */
    public static void afterCommit(Runnable action) {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context == null) action.run();
        else context.afterCommit.add(action);
    }

    private static <T> T begin(boolean readOnly, Callable<T> work) {
        Context context = new Context(readOnly);
        boolean committed = false;
        T result;
        try {
            result = ScopedValue.where(CURRENT, context).<T, Exception>call(work::call);
            if (context.doomed) throw new DataException("rolled back: a transaction inside this one failed");
            for (Connection c : context.connections.values()) c.commit();
            committed = true;
        } catch (Exception e) {
            throw Transaction.<RuntimeException>unchecked(e);
        } finally {
            for (Connection c : context.connections.values()) {
                try {
                    if (!committed) c.rollback();
                } catch (SQLException e) {
                    LOG.log(System.Logger.Level.WARNING, "rollback failed", e);
                }
                try {
                    c.close();
                } catch (SQLException e) {
                    LOG.log(System.Logger.Level.WARNING, "returning a connection failed", e);
                }
            }
        }
        for (Runnable action : context.afterCommit) {
            try {
                action.run();           // the data is committed: a failure here must not look like a failed save
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.ERROR, "an afterCommit action failed", e);
            }
        }
        return result;
    }

    /** The transaction's connection of this pool, or null outside a transaction. */
    static Connection connection(Pool pool) throws SQLException {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context == null) return null;
        if (context.owner != Thread.currentThread()) throw new DataException("a transaction's connection cannot be used from another thread");
        Connection c = context.connections.get(pool);
        if (c == null) {
            c = pool.getConnection();
            boolean ready = false;
            try {
                c.setAutoCommit(false);
                if (context.readOnly && !pool.sqlite()) c.setReadOnly(true);
                ready = true;
            } finally {
                if (!ready) c.close();
            }
            context.connections.put(pool, c);
        }
        return c;
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> E unchecked(Throwable e) throws E { throw (E) e; }
}
