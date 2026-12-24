package io.github.b077as.summer.scheduler;

/** The whole of {@link JobsTest} on MariaDB: {@code -Dsummer.test.mariadb=<url>}. */
public class MariadbJobsTest extends ServerTests {
    public MariadbJobsTest() { super("summer.test.mariadb"); }
}
