package io.github.b077as.summer.scheduler;

import java.time.Instant;

/**
 * What a {@link JobStore} keeps: one row for each name and key. A repeating job has one row, with an empty key. A one-off
 * job has a row per key, and one with an empty key that only says whether it is paused. A lock is a row named
 * {@code #lock}.
 *
 * @param due        when it should next run, or null
 * @param requested  someone asked for a run now, beside the schedule
 * @param owner      the run that holds it, or null
 * @param leaseUntil when the owner is taken for dead
 * @param version    changes with every write: a write names the version it read
 * @param revision   changes when a job is rescheduled or cancelled, so that a run under way keeps its hands off the new time
 */
public record JobRow(String name, String key, Instant due, String schedule, String data, boolean paused, boolean requested,
                     String owner, Instant leaseUntil, long version, long revision, int attempts, String lastError,
                     Instant lastStart, Instant lastEnd) {

    /** True if no run holds the row. */
    public boolean free(Instant now) { return owner == null || !leaseUntil.isAfter(now); }
}
