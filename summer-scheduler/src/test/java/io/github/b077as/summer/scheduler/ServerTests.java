package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The same on a real server, given as {@code -Dsummer.test.<name>=jdbc:...?user=..&password=..}. */
abstract class ServerTests extends DatabaseTests {
    private final String property;

    ServerTests(String property) { this.property = property; }

    @BeforeEach void needsAServer() { assumeTrue(System.getProperty(property) != null, "no -D" + property); }

    @Override protected String url() {
        String url = System.getProperty(property);
        TestDb.drop(url);
        return url;
    }

    /** A real death: no finally block, no shutdown hook, only a lease that nobody renews any more. */
    @Test void anotherInstanceFinishesWhatAKilledProcessStarted() throws Exception {
        String url = url();
        Process victim = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), Victim.class.getName(), url).redirectErrorStream(true).start();
        try (BufferedReader output = victim.inputReader(StandardCharsets.UTF_8)) {
            StringBuilder seen = new StringBuilder();
            for (String line; (line = output.readLine()) != null; ) {
                seen.append(line).append('\n');
                if (line.equals("RUNNING")) break;
            }
            assertTrue(seen.toString().endsWith("RUNNING\n"), seen.toString());
            victim.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        } finally {
            victim.destroyForcibly();
        }

        CountDownLatch ran = new CountDownLatch(1);
        Probe probe = new Probe();
        probe.work = c -> ran.countDown();
        JobStore store = new JdbcJobStore(new TestDb(url), true);
        assertTrue(store.read("close", "a").orElseThrow().owner() != null, "the victim's row is still there, and held");
        start(store, r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe), "--scheduler.poll=100ms", "--scheduler.lease=2s");
        assertEquals(Optional.of(JobState.RUNNING), probe.state("a"), "not before the lease ends");
        assertTrue(ran.await(20, TimeUnit.SECONDS), "never taken over");
        assertEquals("a", probe.seen.getFirst().pem());
    }

    /** The process that is killed: it takes the job and never ends it. */
    public static final class Victim {
        private Victim() { }

        public static void main(String[] args) throws Exception {
            Probe probe = new Probe();
            probe.work = c -> {
                System.out.println("RUNNING");
                System.out.flush();
                try {
                    Thread.sleep(120_000);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            };
            new JobsTest().start(new JdbcJobStore(new TestDb(args[0]), true),
                    r -> r.oneShot("close", Closure.class, JobOptions.NONE, probe), "--scheduler.poll=100ms", "--scheduler.lease=2s");
            probe.now("a", new Closure("a", 1));
            Thread.sleep(120_000);
        }
    }
}
