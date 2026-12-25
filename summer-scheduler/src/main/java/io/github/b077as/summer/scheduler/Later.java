package io.github.b077as.summer.scheduler;

import java.time.Duration;
import java.time.Instant;

/**
 * The ways to say when a job with data runs. A {@link OneShot} has them, inside a {@code @Tx} too; {@link OneShot#with} gives the
 * same ones inside a transaction that you run yourself on a connection.
 */
public interface Later<D> {

    /** Schedules a run, in place of the one waiting for this key. */
    void at(Object key, Instant when, D data);

    /** {@link #at}, this long from now. */
    void in(Object key, Duration delay, D data);

    /** Runs as soon as possible: in a transaction, once that has committed. False, and nothing changes, if this key is already waiting or running. */
    boolean now(Object key, D data);

    /**
     * Runs again and again for this key, by a schedule written as {@link Schedule} says, in place of what this key had:
     * {@code report.repeat(customer.id(), "daily 08:00 in Europe/Rome", data)}. Asked for again with the same schedule, it keeps
     * its next time and only takes the new data. It goes on until {@link #cancel}.
     *
     * @throws IllegalArgumentException if the schedule makes no sense, with a message that says why
     */
    void repeat(Object key, String schedule, D data);

    /** Forgets what is waiting, repeating or failed for this key. A run under way is not stopped, but will not be retried. */
    boolean cancel(Object key);
}
