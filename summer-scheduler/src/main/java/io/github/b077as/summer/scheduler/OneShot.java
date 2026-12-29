package io.github.b077as.summer.scheduler;

import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Work for later, with its data. A subclass is a component; other components take it and say when:
 *
 * <pre>{@code
 * @Job("close-journal")
 * class CloseJournal extends OneShot<Closure> {
 *     @Override
 *     public void run(Closure c) {
 *         ...
 *     }
 * }
 *
 * closeJournal.at(pemId, deadline, new Closure(pemId));
 * }</pre>
 *
 * The key says what the run is about: there is at most one waiting and one running per key. {@link #repeat} makes a key
 * run again and again, each by a schedule of its own. The data is stored as JSON.
 * <p>
 * In a transaction ({@code @Tx} of {@code summer-data}) all this is part of it: if it commits, the job is scheduled, and if it is
 * rolled back, it never was. A job for right now starts after the commit. One that is to stay whatever happens is
 * scheduled in {@code Transaction.separately(...)}.
 */
public abstract class OneShot<D> implements Later<D> {
    private Jobs jobs;
    private String name;

    protected OneShot() { }

    public abstract void run(D data) throws Exception;

    @Override public final void at(Object key, Instant when, D data) { jobs().schedule(null, name, key, when, data); }

    @Override public final void in(Object key, Duration delay, D data) { at(key, jobs().now().plus(delay), data); }

    @Override public final boolean now(Object key, D data) { return jobs().scheduleNow(null, name, key, data); }

    @Override public final void repeat(Object key, String schedule, D data) { jobs().repeat(null, name, key, schedule, data); }

    @Override public final boolean cancel(Object key) { return jobs().cancel(null, name, key); }

    /** Empty if nothing waits, runs or has failed for this key. In a transaction, with what that has scheduled. */
    public final Optional<JobState> state(Object key) { return jobs().state(name, key); }

    /**
     * The same, written through your connection, for a transaction that you run yourself with JDBC: the job is scheduled if it
     * commits, and not otherwise. It starts within {@code scheduler.poll} of the commit. Needs the database store. In a
     * {@code @Tx} it is not needed.
     */
    public final Later<D> with(Connection connection) {
        Jobs jobs = jobs();
        JobStore joined = jobs.store().on(connection);
        return new Later<D>() {
            @Override public void at(Object key, Instant when, D data) { jobs.schedule(joined, name, key, when, data); }

            @Override public void in(Object key, Duration delay, D data) { at(key, jobs.now().plus(delay), data); }

            @Override public boolean now(Object key, D data) { return jobs.scheduleNow(joined, name, key, data); }

            @Override public void repeat(Object key, String schedule, D data) { jobs.repeat(joined, name, key, schedule, data); }

            @Override public boolean cancel(Object key) { return jobs.cancel(joined, name, key); }
        };
    }

    final void bind(Jobs jobs, String name) {
        this.jobs = jobs;
        this.name = name;
    }

    private Jobs jobs() {
        if (jobs == null) throw new IllegalStateException(getClass().getSimpleName()
                + " is not ready: schedule from @PostInit or later, and the application needs @Use(Scheduler.class)");
        return jobs;
    }
}
