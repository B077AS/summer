package io.github.b077as.summer.scheduler;

/** The whole of {@link JobsTest} on PostgreSQL: {@code -Dsummer.test.jdbc=<url>}. */
public class PostgresJobsTest extends ServerTests {
    public PostgresJobsTest() { super("summer.test.jdbc"); }
}
