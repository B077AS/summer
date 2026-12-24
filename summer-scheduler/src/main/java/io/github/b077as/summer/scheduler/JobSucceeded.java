package io.github.b077as.summer.scheduler;

import java.time.Duration;

/**
 * Published after a run that ended well, once that is recorded. {@code key} is empty for a repeating job.
 *
 * @param attempt 1, or more if earlier ones failed
 */
public record JobSucceeded(String name, String key, int attempt, Duration took) { }
