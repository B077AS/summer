package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use({Scheduler.class, JdbcSchedule.class})} keeps the jobs in your database, in one table, {@code summer_jobs}.
 * Instances that share the database share the work; there is nothing else to switch on. The application provides the
 * {@link javax.sql.DataSource}, a pooled one. The table is created when missing, unless
 * {@code scheduler.jdbc.create-tables} is false. Tested on PostgreSQL and H2.
 */
@Module
@Use(JdbcJobStore.class)
public class JdbcSchedule {
    private JdbcSchedule() { }
}
