package io.github.b077as.summer.scheduler;

/** Where a one-off job stands. One that succeeded is gone, and has no state. */
public enum JobState {
    WAITING,
    RUNNING,
    /** It threw, and no retries are left. It stays until it is scheduled again or cancelled. */
    FAILED
}
