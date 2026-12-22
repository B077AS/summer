package io.github.b077as.summer.scheduler;

import java.time.Instant;

/**
 * One job, for a status page.
 *
 * @param schedule null for a one-off job
 * @param running  runs under way, on any instance
 * @param waiting  runs to come
 * @param next     the earliest of them, or null
 */
public record JobInfo(String name, String schedule, boolean paused, int running, int waiting, int failed, Instant next,
                      Instant lastStart, Instant lastEnd, String lastError) { }
