package io.github.b077as.summer.data;

import io.github.b077as.summer.core.CurrentTransaction;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One transaction for everything {@link Db} and repositories do inside it. Any exception rolls it back. One started inside
 * another joins it. It belongs to the thread that started it. Code that asks the {@code DataSource} for a connection itself
 * is not part of it.
 */
public final class Transaction {
    private static final System.Logger LOG = System.getLogger(Transaction.class.getName());
    private static final ScopedValue<Context> CURRENT = ScopedValue.newInstance();
    private static final ScopedValue<Integer> LIMIT = ScopedValue.newInstance();
    private static final String ENDED = "the database ended this transaction after an earlier error (a deadlock, a row changed meanwhile, a time limit, a full disk): it is rolled back, and takes no more";
    /** MariaDB's ER_CHECKREAD. */
    private static final int RECORD_CHANGED = 1020;

    /** Work that may throw. */
    @FunctionalInterface
    public interface Work {
        void run() throws Exception;
    }

    private record Ending(Object source, Consumer<Boolean> action) { }

    private static final class Context extends CurrentTransaction {
        final boolean readOnly;
        final Thread owner = Thread.currentThread();
        /** What {@link Pool#NAME} was at its start: one that joins does not move it. */
        final String pool = Pool.NAME.isBound() ? Pool.NAME.get() : null;
        final Map<Pool, Connection> connections = new LinkedHashMap<>(2);
        final List<Runnable> afterCommit = new ArrayList<>(0);
        final List<Runnable> undo = new ArrayList<>(0);
        final List<Ending> endings = new ArrayList<>(0);
        /** The databases that have committed. */
        final Set<Pool> kept = new HashSet<>(2);
        boolean doomed;
        /** The database has rolled it back by itself, or may have. */
        boolean ended;
        /** The one database written to. */
        Pool written;

        /** What other modules keep in it. */
        private Map<Object, Object> parts;

        Context(boolean readOnly) { this.readOnly = readOnly; }

        <T> T run(Callable<T> work) throws Exception { return during(work); }

        @Override public <C> C with(Object source, Class<C> type, String what, boolean writes) {
            if (!(source instanceof Pool pool)) {
                if (!writes) return null;
                throw new DataException(what + ": a transaction (@Tx) is running, and this writes to a DataSource that is not its own. "
                        + "Do it in Transaction.separately(...), where it stays whatever happens to the transaction, or in Transaction.afterCommit(...)");
            }
            if (writes) writing(pool, what, true);
            try {
                Connection c = connection(pool);
                Db.notWhileReading(pool, c, what);
                return type.cast(c);
            } catch (SQLException e) {
                throw DataException.of(what, e);
            }
        }

        @Override public void failed(Object source, Exception error) {
            if (source instanceof Pool pool && error instanceof SQLException e) Transaction.failed(pool, e);
        }

        @Override public <C> C held(Object source, Class<C> type) {
            // once the database has ended it by itself, nothing is held there
            if (ended || owner != Thread.currentThread() || !(source instanceof Pool pool) || !pool.sqlite()) return null;
            return type.cast(connections.get(pool));
        }

        @Override public boolean readOnly() { return readOnly; }

        @Override public void onEnd(Object source, Consumer<Boolean> action) { endings.add(new Ending(source, action)); }

        @Override public void onCommit(Runnable action) { afterCommit.add(action); }

        @Override public <T> T part(Object owner, Class<T> type, Supplier<T> first) {
            if (parts == null) parts = new IdentityHashMap<>();
            return type.cast(parts.computeIfAbsent(owner, o -> first.get()));
        }
    }

    private Transaction() { }

    public static boolean active() { return CURRENT.isBound() && CURRENT.get() != null; }

    /** Whether what is read now can be changed by the same transaction meanwhile. */
    static boolean writable() { return active() && !CURRENT.get().readOnly; }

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

    /**
     * As {@link #call(boolean, Callable)}. Each statement in it may take this long, whatever {@code db.query.timeout} says; zero is
     * no limit. In whole seconds, rounded up. One inside another has its own while it runs.
     */
    public static <T> T call(boolean readOnly, Duration timeout, Callable<T> work) {
        if (timeout.isNegative()) throw new IllegalArgumentException("a time limit is not negative");
        return ScopedValue.where(LIMIT, Db.seconds(timeout)).call(() -> call(readOnly, work));
    }

    /** For generated code: as the others, on the connections of a pool of {@code db.pools}. {@code timeout} may be null. */
    public static <T> T call(boolean readOnly, Duration timeout, String pool, Callable<T> work) {
        return ScopedValue.where(Pool.NAME, pool).call(() -> timeout == null ? call(readOnly, work) : call(readOnly, timeout, work));
    }

    /** What {@code @Tx(timeout)} says here, in seconds, or null. */
    static Integer limit() { return LIMIT.isBound() ? LIMIT.get() : null; }

    /** Runs once the transaction has committed, at once if there is none. For e-mails and messages. */
    public static void afterCommit(Runnable action) {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context == null) action.run();
        else context.afterCommit.add(action);
    }

    /** For repositories: what gives a saved object its old id and version back, should this transaction not commit. */
    static void onRollback(Runnable undo) {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context != null) context.undo.add(undo);
    }

    /** Nothing more is done in this transaction. */
    static void ended() {
        if (active()) CURRENT.get().ended = CURRENT.get().doomed = true;
    }

    /**
     * After an error, some databases roll the whole transaction back: MySQL, MariaDB and H2 after a deadlock, MariaDB at
     * REPEATABLE READ when a row to be written has changed since it was first read, SQLite when the disk is full. If the caller
     * caught it and went on, what came next would be kept without what came before.
     */
    static void failed(Pool pool, SQLException e) {
        Connection c = active() ? CURRENT.get().connections.get(pool) : null;
        if (c == null) return;
        if (!pool.sqlite()) {
            if ("40001".equals(e.getSQLState()) || pool.mysql() && e.getErrorCode() == RECORD_CHANGED) ended();
            return;
        }
        try {
            execute(c, "begin");
            ended();            // it could begin, so there was none any more
        } catch (SQLException still) {
            if (!String.valueOf(still.getMessage()).contains("within a transaction")) ended();
        }
    }

    private static <T> T begin(boolean readOnly, Callable<T> work) {
        Context context = new Context(readOnly);
        boolean committed = false;
        T result;
        try {
            result = ScopedValue.where(CURRENT, context).<T, Exception>call(() -> context.run(work));
            if (context.ended) throw new DataException(ENDED);
            if (context.doomed) throw new DataException("rolled back: a transaction inside this one failed");
            // the one written to comes last: if another cannot end, nothing is kept
            var order = new ArrayList<>(context.connections.entrySet());
            order.sort(Comparator.comparing(joined -> joined.getKey() == context.written));
            for (var joined : order) {
                try {
                    if (joined.getKey().sqlite()) execute(joined.getValue(), "commit");
                    else joined.getValue().commit();
                    context.kept.add(joined.getKey());
                } catch (SQLException e) {
                    throw DataException.of("commit", e);
                }
            }
            committed = true;
            for (var joined : context.connections.entrySet()) {
                try {
                    // otherwise the pool finds a transaction mode still on and rolls back what was just committed
                    if (!joined.getKey().sqlite()) joined.getValue().setAutoCommit(true);
                } catch (SQLException e) {
                    LOG.log(System.Logger.Level.DEBUG, "ending transaction mode failed", e);    // the pool sorts it out
                }
            }
        } catch (Exception e) {
            throw Transaction.<RuntimeException>unchecked(e);
        } finally {
            for (var joined : context.connections.entrySet()) {
                Pool pool = joined.getKey();
                Connection c = joined.getValue();
                try {
                    if (!committed) {
                        if (pool.sqlite()) execute(c, "rollback");
                        else c.rollback();
                    }
                } catch (SQLException e) {
                    LOG.log(context.ended ? System.Logger.Level.DEBUG : System.Logger.Level.WARNING, "rollback failed", e);
                }
                try {
                    c.close();
                } catch (SQLException e) {
                    LOG.log(System.Logger.Level.WARNING, "returning a connection failed", e);
                } finally {
                    if (pool.sqlite() && !context.readOnly) pool.unlockWriter();
                }
            }
            if (!committed) context.undo.reversed().forEach(Runnable::run);
            for (Ending ending : context.endings) {
                try {
                    ending.action.accept(context.kept.contains(ending.source));
                } catch (RuntimeException e) {      // must not hide why it was rolled back
                    LOG.log(System.Logger.Level.ERROR, "what had to be done at the end of a transaction failed", e);
                }
            }
        }
        for (Runnable action : context.afterCommit) {
            try {
                action.run();           // the data is committed: a failure here must not look like a failed save
            } catch (Exception e) {     // a checked one too: a transaction inside it passes it on
                LOG.log(System.Logger.Level.ERROR, "an afterCommit action failed", e);
            }
        }
        return result;
    }

    /** Refuses the second database: committing the first and then failing on the second would keep half of the work. */
    static void writing(Pool pool, String sql, boolean surely) {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context == null) return;
        // only PostgreSQL and MySQL would refuse it themselves
        if (context.readOnly && surely) throw new DataException("this transaction is read-only (@Tx(readOnly = true)): " + sql);
        if (context.written != null && context.written != pool) {
            throw new DataException("a transaction writes to one database: nothing can commit two together. "
                    + "Run the other write in Transaction.separately(...)");
        }
        context.written = pool;
    }

    /** The transaction's connection of this pool, or null outside a transaction. */
    static Connection connection(Pool pool) throws SQLException {
        Context context = CURRENT.isBound() ? CURRENT.get() : null;
        if (context == null) return null;
        if (context.owner != Thread.currentThread()) throw new DataException("a transaction's connection cannot be used from another thread");
        if (context.ended) throw new DataException(ENDED);
        Connection c = context.connections.get(pool);
        if (c == null) {
            boolean writes = pool.sqlite() && !context.readOnly;
            if (writes) pool.lockWriter();      // before taking a connection, so that waiting holds none
            boolean ready = false;
            try {
                c = pool.connection(context.pool);
                if (pool.sqlite()) {
                    // said here: the driver would begin again after its commit, taking the lock a second time
                    execute(c, context.readOnly ? "begin" : "begin immediate");
                } else {
                    c.setAutoCommit(false);
                    if (context.readOnly) c.setReadOnly(true);
                }
                ready = true;
            } finally {
                if (!ready) {
                    try {
                        if (c != null) c.close();
                    } finally {
                        if (writes) pool.unlockWriter();
                    }
                }
            }
            context.connections.put(pool, c);
        }
        return c;
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @SuppressWarnings("unchecked")
    static <E extends Throwable> E unchecked(Throwable e) throws E { throw (E) e; }
}
