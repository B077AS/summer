package io.github.b077as.summer.scheduler;

import java.time.Instant;

/**
 * What is scheduled for one key of a {@link OneShot}, for a page that lists them.
 *
 * @param schedule null if it runs once
 * @param next     when it runs next, or null
 */
public record JobEntry(String key, String schedule, JobState state, Instant next, Instant lastStart, Instant lastEnd, String lastError) { }
