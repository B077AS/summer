package io.github.b077as.summer.scheduler;

import java.time.Instant;

/** A {@link JobRow} being changed. */
final class Draft {
    final String name;
    final String key;
    final long version;
    Instant due;
    String schedule;
    String data;
    boolean paused;
    boolean requested;
    String owner;
    Instant leaseUntil;
    long revision;
    int attempts;
    String lastError;
    Instant lastStart;
    Instant lastEnd;
    Instant planned;

    Draft(String name, String key) {
        this.name = name;
        this.key = key;
        this.version = 0;
    }

    Draft(JobRow r) {
        name = r.name();
        key = r.key();
        version = r.version();
        due = r.due();
        schedule = r.schedule();
        data = r.data();
        paused = r.paused();
        requested = r.requested();
        owner = r.owner();
        leaseUntil = r.leaseUntil();
        revision = r.revision();
        attempts = r.attempts();
        lastError = r.lastError();
        lastStart = r.lastStart();
        lastEnd = r.lastEnd();
        planned = r.planned();
    }

    JobRow row() {
        return new JobRow(name, key, due, schedule, data, paused, requested, owner, leaseUntil, version, revision, attempts,
                lastError, lastStart, lastEnd, planned);
    }
}
