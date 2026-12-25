package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use({Scheduler.class, JdbcSchedule.class})} keeps the jobs in your database, in one table, {@code summer_jobs}.
 * Instances that share the database share the work; there is nothing else to switch on. The application provides the
 * {@link javax.sql.DataSource}, a pooled one. The table is created when missing, unless
 * {@code scheduler.jdbc.create-tables} is false. Tested on PostgreSQL 17, MySQL 8.4, MariaDB 11.4, SQLite and H2;
 * another database stops the start. The claims need {@code SKIP LOCKED}, which MySQL has from 8.0 and MariaDB from 10.6.
 * <p>
 * What is scheduled in a {@code @Tx} commits or rolls back with it, if the {@code DataSource} is the main {@code db.*} of
 * {@code summer-data}. With {@code scheduler.pool=jobs} the scheduler's own work, such as looking for jobs that are due, has the
 * connections of {@code db.pools.jobs}: then a busy application cannot hold up the scheduler, nor the other way round. A
 * job's own code takes its connections as any other code does.
 * <p>
 * SQLite has one writer at a time: a job waits for a transaction that is open, and all instances are on one machine.
 */
@Module
@Use(JdbcJobStore.class)
public class JdbcSchedule {
    private JdbcSchedule() { }
}
