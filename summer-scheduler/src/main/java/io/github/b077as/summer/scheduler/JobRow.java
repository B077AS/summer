package io.github.b077as.summer.scheduler;

import java.time.Instant;

/**
 * What a {@link JobStore} keeps: one row for each name and key. A repeating job has one row, with an empty key. A
 * {@link OneShot} has a row for each key, whether that runs once or repeats, and one with an empty key that only says whether
 * the job is paused. A lock is a row named {@code #lock}.
 *
 * @param due        when it should next run, or null
 * @param schedule   the written schedule of what repeats, or null
 * @param data       the data of a {@link OneShot}, as JSON
 * @param requested  someone asked for a run now, beside the schedule
 * @param owner      the run that holds it, or null
 * @param leaseUntil when the owner is taken for dead
 * @param version    changes with every write: a write names the version it read
 * @param revision   changes when a job is rescheduled or cancelled, so that a run under way keeps its hands off the new time
 * @param planned    while {@code due} is the time of a retry: when the schedule itself comes next, or null
 */
public record JobRow(String name, String key, Instant due, String schedule, String data, boolean paused, boolean requested,
                     String owner, Instant leaseUntil, long version, long revision, int attempts, String lastError,
                     Instant lastStart, Instant lastEnd, Instant planned) {

    /** True if no run holds the row. */
    public boolean free(Instant now) { return owner == null || !leaseUntil.isAfter(now); }

    /** This row as it is once written: one version later. */
    JobRow next() {
        return new JobRow(name, key, due, schedule, data, paused, requested, owner, leaseUntil, version + 1, revision, attempts,
                lastError, lastStart, lastEnd, planned);
    }

    JobRow named(String other) {
        return new JobRow(other, key, due, schedule, data, paused, requested, owner, leaseUntil, version, revision, attempts,
                lastError, lastStart, lastEnd, planned);
    }

    /** Only a time, to look others up by. */
    static JobRow at(String name, Instant due) {
        return new JobRow(name, "", due, null, null, false, false, null, null, 0, 0, 0, null, null, null, null);
    }
}
