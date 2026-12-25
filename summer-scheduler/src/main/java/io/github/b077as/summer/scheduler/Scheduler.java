package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Provide;
import io.github.b077as.summer.core.Use;
import io.github.b077as.summer.core.When;

import javax.sql.DataSource;
import java.util.List;
import java.util.Optional;

/**
 * {@code @Use(Scheduler.class)} on the application runs its jobs: the methods with {@link Every}, {@link Daily},
 * {@link Weekly}, {@link Monthly} or {@link Cron}, and the {@link OneShot} classes.
 * <p>
 * Jobs live in memory ({@code scheduler.store=memory}, the default). {@code scheduler.store=database} keeps them in your
 * database, in one table, {@code summer_jobs}: they survive a restart, and instances that share the database share the work; there
 * is nothing else to switch on. The database is the main one of {@code summer-data}, or the {@link DataSource} the application
 * provides, a pooled one (of several, the one named {@code dataSource}). Another one is meant by its name:
 * {@code scheduler.store=blog} with {@code @Databases("blog")}, or with a {@code DataSource} component of that name. The table is created when missing, unless
 * {@code scheduler.jdbc.create-tables} is false. Tested on PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite and H2; another database
 * stops the start. The claims need {@code SKIP LOCKED}, which MySQL has from 8.0 and MariaDB from 10.6. SQLite has one writer at a
 * time: a job waits for a transaction that is open, and all instances are on one machine.
 * <p>
 * What is scheduled in a {@code @Tx} commits or rolls back with it, if that transaction writes to the database the jobs are in. With {@code scheduler.pool=jobs} the scheduler's own work, such as looking for jobs that are due, has the
 * connections of {@code db.pools.jobs}: then a busy application cannot hold up the scheduler, nor the other way round. A job's own
 * code takes its connections as any other code does.
 * <p>
 * Properties, all optional: {@code scheduler.zone}, {@code scheduler.poll} (5s), {@code scheduler.lease} (1m),
 * {@code scheduler.max-running} (100), {@code scheduler.shutdown-wait} (30s), {@code scheduler.manual} (tests: nothing runs
 * until {@link Jobs#advance}), {@code scheduler.store}, {@code scheduler.pool}, and per job {@code scheduler.jobs.<name>.schedule} and {@code .enabled}.
 * <p>
 * A program that is not a Summer application uses {@link Jobs#builder()} instead.
 */
@Module
@Use(Jobs.class)
public class Scheduler {
    private Scheduler() { }

    /** {@code all} is there only so that every database exists by now: which is which, the container knows. */
    @Provide @When(missing = JobStore.class)
    public static JobStore jobStore(@Config("scheduler.store") @Default("memory") String store, Optional<DataSource> dataSource, List<DataSource> all,
                                    @Config("scheduler.jdbc.create-tables") @Default("true") boolean create,
                                    @Config("scheduler.pool") @Default("") String pool) {
        String name = store.strip();
        return switch (name) {
            case "memory" -> new MemoryJobStore();
            case "database" -> new JdbcJobStore(dataSource.orElseThrow(() -> new ConfigException(List.of("scheduler.store=database needs a database: add "
                    + "Database.class, from summer-data, to your @Use, or provide a DataSource (of several, one named dataSource)"))), create, pool);
            default -> new JdbcJobStore(Container.current(DataSource.class, name).or(() -> Container.current(DataSource.class, name + "Pool")).orElseThrow(() ->
                    new ConfigException(List.of("scheduler.store is neither memory nor database, nor the name of one of your databases (@Databases)"))), create, pool);
        };
    }
}
