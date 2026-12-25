package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Scheduler.class)} on the application runs its jobs: the methods with {@link Every}, {@link Daily},
 * {@link Weekly}, {@link Monthly} or {@link Cron}, and the {@link OneShot} classes. Jobs live in memory unless the
 * application also uses a database store.
 * <p>
 * Properties, all optional: {@code scheduler.zone}, {@code scheduler.poll} (5s), {@code scheduler.lease} (1m),
 * {@code scheduler.max-running} (100), {@code scheduler.shutdown-wait} (30s), {@code scheduler.manual} (tests: nothing runs
 * until {@link Jobs#advance}), {@code scheduler.pool} (see {@link JdbcSchedule}), and per job {@code scheduler.jobs.<name>.schedule} and {@code .enabled}.
 * <p>
 * A program that is not a Summer application uses {@link Jobs#builder()} instead.
 */
@Module
@Use({Jobs.class, MemoryJobStore.class})
public class Scheduler {
    private Scheduler() { }
}
