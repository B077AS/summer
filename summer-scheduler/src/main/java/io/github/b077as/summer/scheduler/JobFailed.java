package io.github.b077as.summer.scheduler;

/** Published after a run that threw or timed out. {@code key} is empty for a repeating job. */
public record JobFailed(String name, String key, int attempt, Throwable error, boolean willRetry) { }
