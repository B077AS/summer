package io.github.b077as.summer.scheduler;

import java.time.Duration;
import java.time.Instant;

/**
 * The ways to say when a one-off job runs. A {@link OneShot} has them; {@link OneShot#with} gives the same ones inside a
 * transaction of yours.
 */
public interface Later<D> {

    /** Schedules a run, in place of the one waiting for this key. */
    void at(Object key, Instant when, D data);

    /** {@link #at}, this long from now. */
    void in(Object key, Duration delay, D data);

    /** Runs as soon as possible. False, and nothing changes, if this key is already waiting or running. */
    boolean now(Object key, D data);

    /** Forgets the waiting or failed run of this key. A run under way is not stopped, but will not be retried. */
    boolean cancel(Object key);
}
