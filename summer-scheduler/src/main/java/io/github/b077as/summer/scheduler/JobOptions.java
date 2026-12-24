package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Converters;

import java.time.Duration;

/** What the annotations beside a schedule say. The generated wiring builds it from {@link #NONE}. */
public record JobOptions(boolean overlapping, String lockName, int retries, Duration retryAfter, Duration limit,
                         boolean startup, boolean skipping, String formerName, int rank) {
    public static final JobOptions NONE = new JobOptions(false, null, 0, Duration.ZERO, null, false, false, null, Priority.NORMAL);

    public JobOptions overlap() {
        return new JobOptions(true, lockName, retries, retryAfter, limit, startup, skipping, formerName, rank);
    }

    public JobOptions lock(String name) {
        return new JobOptions(overlapping, name, retries, retryAfter, limit, startup, skipping, formerName, rank);
    }

    public JobOptions retry(int times, String after) {
        return new JobOptions(overlapping, lockName, times, Converters.DURATION.parse().apply(after), limit, startup, skipping, formerName, rank);
    }

    public JobOptions timeout(String after) {
        return new JobOptions(overlapping, lockName, retries, retryAfter, Converters.DURATION.parse().apply(after), startup, skipping, formerName, rank);
    }

    public JobOptions atStartup() {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, true, skipping, formerName, rank);
    }

    public JobOptions skipMissed() {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, startup, true, formerName, rank);
    }

    public JobOptions formerly(String name) {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, startup, skipping, name, rank);
    }

    /** @param rank {@link Priority#HIGH}, {@link Priority#LOW} or a number: the higher goes first */
    public JobOptions priority(int rank) {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, startup, skipping, formerName, rank);
    }
}
