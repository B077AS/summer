package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Task;

/**
 * For the generated wiring: it lists the application's jobs, and starts them when every other component has started. It is
 * also what stops first, while the jobs' dependencies are still there.
 */
public final class JobRunner {
    private final Jobs jobs;

    public JobRunner(Jobs jobs) { this.jobs = jobs; }

    public void repeat(String name, String schedule, JobOptions options, Task action) { jobs.repeat(name, schedule, options, action); }

    /** Before the jobs whose schedules name them. */
    public void daysOff(String name, DaysOff days) { jobs.daysOff(name, days); }

    public <D> void oneShot(String name, Class<D> data, JobOptions options, OneShot<D> job) { jobs.oneShot(name, data, options, job); }

    public void start() { jobs.start(); }

    public void stop() { jobs.stop(); }
}
