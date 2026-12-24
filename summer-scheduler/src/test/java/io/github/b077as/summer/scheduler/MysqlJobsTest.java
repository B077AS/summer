package io.github.b077as.summer.scheduler;

/** The whole of {@link JobsTest} on MySQL: {@code -Dsummer.test.mysql=<url>}. */
public class MysqlJobsTest extends ServerTests {
    public MysqlJobsTest() { super("summer.test.mysql"); }
}
