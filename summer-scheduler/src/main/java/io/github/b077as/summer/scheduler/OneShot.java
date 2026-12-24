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
 *     @Override public void run(Closure c) { ... }
 * }
 *
 * closeJournal.at(pemId, deadline, new Closure(pemId));
 * }</pre>
 *
 * The key says what the run is about: there is at most one waiting and one running per key. {@link #repeat} makes a key
 * run again and again, each by a schedule of its own. The data is stored as JSON.
 */
public abstract class OneShot<D> implements Later<D> {
    private Jobs jobs;
    private String name;

    protected OneShot() { }

    public abstract void run(D data) throws Exception;

    @Override public final void at(Object key, Instant when, D data) { jobs().schedule(jobs().store(), name, key, when, data); }

    @Override public final void in(Object key, Duration delay, D data) { at(key, jobs().now().plus(delay), data); }

    @Override public final boolean now(Object key, D data) { return jobs().scheduleNow(jobs().store(), name, key, data); }

    @Override public final void repeat(Object key, String schedule, D data) { jobs().repeat(jobs().store(), name, key, schedule, data); }

    @Override public final boolean cancel(Object key) { return jobs().cancel(jobs().store(), name, key); }

    public final Optional<JobState> state(Object key) { return jobs().state(name, key); }

    /**
     * The same, written through your connection: the job is scheduled if your transaction commits, and not otherwise. It
     * starts within {@code scheduler.poll} of the commit. Needs the database store.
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
                + " is not ready: schedule from @Start or later, and the application needs @Use(Scheduler.class)");
        return jobs;
    }
}
