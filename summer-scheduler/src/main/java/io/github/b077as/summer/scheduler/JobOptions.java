package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Converters;

import java.time.Duration;

/** What the annotations beside a schedule say. The generated wiring builds it from {@link #NONE}. */
public record JobOptions(boolean overlapping, String lockName, int retries, Duration retryAfter, Duration limit,
                         boolean startup, boolean skipping, String formerName) {

    public static final JobOptions NONE = new JobOptions(false, null, 0, Duration.ZERO, null, false, false, null);

    public JobOptions overlap() {
        return new JobOptions(true, lockName, retries, retryAfter, limit, startup, skipping, formerName);
    }

    public JobOptions lock(String name) {
        return new JobOptions(overlapping, name, retries, retryAfter, limit, startup, skipping, formerName);
    }

    public JobOptions retry(int times, String after) {
        return new JobOptions(overlapping, lockName, times, Converters.DURATION.parse().apply(after), limit, startup, skipping, formerName);
    }

    public JobOptions timeout(String after) {
        return new JobOptions(overlapping, lockName, retries, retryAfter, Converters.DURATION.parse().apply(after), startup, skipping, formerName);
    }

    public JobOptions atStartup() {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, true, skipping, formerName);
    }

    public JobOptions skipMissed() {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, startup, true, formerName);
    }

    public JobOptions formerly(String name) {
        return new JobOptions(overlapping, lockName, retries, retryAfter, limit, startup, skipping, name);
    }
}
