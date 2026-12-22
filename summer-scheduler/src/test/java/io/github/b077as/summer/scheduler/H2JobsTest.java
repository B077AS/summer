package io.github.b077as.summer.scheduler;

/** The whole of {@link JobsTest} on H2, and what only a database can do. */
public class H2JobsTest extends DatabaseTests {
    public H2JobsTest() { }

    @Override protected String url() { return TestDb.h2(); }
}
