package io.github.b077as.summer.core;

import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * For modules, not for applications: the transaction that this thread is in. {@code summer-data} runs one, and another module can
 * have what it writes committed or undone with it, without the two knowing each other.
 */
public abstract class CurrentTransaction {
    private static final ScopedValue<CurrentTransaction> CURRENT = ScopedValue.newInstance();

    protected CurrentTransaction() { }

    /** Null outside a transaction. */
    public static CurrentTransaction get() { return CURRENT.isBound() ? CURRENT.get() : null; }

    /** For whoever runs it: it is the current one while {@code work} runs. */
    protected final <T> T during(Callable<T> work) throws Exception { return ScopedValue.where(CURRENT, this).<T, Exception>call(work::call); }

    /**
     * What it writes to {@code source} with, such as the {@code Connection} it has of a {@code DataSource}: not to be committed,
     * rolled back or closed.
     *
     * @param what   what is about to be done, for the message of an error
     * @param writes whether that changes data
     * @return null if it does not know {@code source} and nothing is to be written: read it as if there were no transaction
     * @throws RuntimeException if it cannot: it only reads, writes elsewhere, or does not know where to write
     */
    public abstract <C> C with(Object source, Class<C> type, String what, boolean writes);

    /**
     * What was done with {@link #with} ended in this error. Some errors end the whole transaction, as a deadlock does on MySQL, MariaDB and
     * H2: then nothing more may be done in it, and nothing committed, even if the caller catches the error and goes on.
     */
    public void failed(Object source, Exception error) { }

    /** Runs {@code action} once it has committed, and never if it does not. */
    public abstract void onCommit(Runnable action);

    /**
     * For what has to stay whatever becomes of this transaction, such as a failed login that was counted. It is written on another
     * connection, but where a database has one writer (SQLite) that would wait for this transaction, which waits for it.
     *
     * @return the connection to use instead, not to be committed, rolled back or closed; {@link #onEnd} then has to write it
     *         again if it was not kept. Null if another connection does not have to wait
     */
    public <C> C held(Object source, Class<C> type) { return null; }

    /** Whether nothing may be written to what {@link #held} gives. */
    public boolean readOnly() { return false; }

    /**
     * Runs {@code action} when this has ended either way and holds nothing any more, before what {@link #onCommit} was given. It is told
     * whether what was written to {@code source} was kept.
     */
    public void onEnd(Object source, Consumer<Boolean> action) { throw new UnsupportedOperationException(); }

    /** Something of {@code owner}'s that lasts as long as this transaction, made the first time. */
    public abstract <T> T part(Object owner, Class<T> type, Supplier<T> first);
}
