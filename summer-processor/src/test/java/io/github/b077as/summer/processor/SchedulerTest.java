package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.scheduler.Jobs;
import io.github.b077as.summer.scheduler.JobInfo;
import io.github.b077as.summer.scheduler.OneShot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Jobs as an application writes them: found, wired, run on a clock the test moves, and refused at build time when wrong. */
class SchedulerTest {
    @TempDir Path dir;

    private static final String IMPORTS = "import io.github.b077as.summer.scheduler.*; import static java.time.DayOfWeek.MONDAY; ";

    private static final String LOG = IMPORTS + "@Component public class Log implements java.util.function.Supplier<String> {"
            + " private final List<String> lines = new java.util.concurrent.CopyOnWriteArrayList<>();"
            + " public void add(String line) { lines.add(line); }"
            + " public String get() { String all = String.join(\" \", lines); lines.clear(); return all; } }";

    private static final String MAINTENANCE = IMPORTS + "@Component public class Maintenance { private final Log log;"
            + " public Maintenance(Log log) { this.log = log; }"
            + " @Every(\"10m\") void sendPending() { log.add(\"send\"); }"
            + " @Daily(\"03:00\") @AtStartup @Job(\"purge\") void purgeLogs() { log.add(\"purge\"); }"
            + " @Weekly(on = MONDAY, at = \"09:00\") void report() { log.add(\"report\"); }"
            + " @Monthly(day = Monthly.LAST, at = \"23:00\") void rollover() { log.add(\"rollover\"); }"
            + " @Every(value = \"1h\", between = \"08:00-18:00\", on = MONDAY) @Lock(\"office\") void officeHours() { log.add(\"office\"); }"
            + " @Cron(\"0 30 2 ? * MON#1\") @Retry(times = 2) @Timeout(\"1m\") void odd() { log.add(\"odd\"); } }";

    private static final String CLOSE = IMPORTS + "@Job(\"close-journal\") public class CloseJournal extends OneShot<CloseJournal.Closure> {"
            + " public record Closure(UUID pem, List<String> notes) { }"
            + " private final Log log;"
            + " public CloseJournal(Log log) { this.log = log; }"
            + " public void run(Closure c) { log.add(\"close:\" + c.notes()); } }";

    /** A component that schedules from its own start, and asks the jobs what they are. */
    private static final String OPENER = IMPORTS + "@Component public class Opener { "
            + " private final CloseJournal close;"
            + " public Opener(CloseJournal close) { this.close = close; }"
            + " @PostInit void open() { close.in(\"a\", Duration.ofHours(24), new CloseJournal.Closure(new UUID(1, 2), List.of(\"x\", \"y\"))); } }";

    private Compile compiled() throws IOException {
        return new Compile(dir.resolve("app")).sources("t", IMPORTS + "@App @Use(Scheduler.class) public class Main { }",
                LOG, MAINTENANCE, CLOSE, OPENER).expectSuccess();
    }

    @Test void jobsRunWhenTheClockReachesThem() throws Exception {
        Compile compiled = compiled();
        try (Container app = compiled.app("t.MainWiring").property("scheduler.manual", "true").property("scheduler.zone", "UTC")
                .property("scheduler.jobs.maintenance.report.enabled", "false").start()) {
            Jobs jobs = app.get(Jobs.class);
            assertEquals(List.of("close-journal", "maintenance.odd", "maintenance.office-hours", "maintenance.rollover",
                    "maintenance.send-pending", "purge"), jobs.list().stream().map(JobInfo::name).sorted().toList());
            jobs.advance(Duration.ZERO);
            String first = (String) compiled.value(app, "t.Log");
            assertTrue(first.contains("purge") && first.contains("send"), first);
            jobs.advance(Duration.ofHours(24));
            String day = (String) compiled.value(app, "t.Log");
            assertTrue(day.contains("close:[x, y]"), day);
            assertEquals(144, Pattern.compile("send").matcher(day).results().count(), day);
            assertEquals(1, Pattern.compile("purge").matcher(day).results().count(), day);
        }
    }

    @Test void theyAlsoRunByThemselves() throws Exception {
        Compile compiled = compiled();
        try (Container app = compiled.app("t.MainWiring").start()) {
            StringBuilder seen = new StringBuilder();
            long end = System.nanoTime() + 10_000_000_000L;
            while (!(seen.indexOf("send") >= 0 && seen.indexOf("purge") >= 0) && System.nanoTime() < end) {
                Thread.sleep(20);
                seen.append(' ').append(compiled.value(app, "t.Log"));
            }
            assertTrue(seen.indexOf("send") >= 0 && seen.indexOf("purge") >= 0, seen.toString());
        }
    }

    private static final String DATABASE = "@Module public class Database {"
            + " @Provide javax.sql.DataSource source(@Config(\"db.url\") String url) {"
            + " return io.github.b077as.summer.processor.TestDb.at(url); } }";

    /** Shapes a real application needs: a job that sleeps until there is work, and is woken. */
    private static final String CENSUS = IMPORTS + "@Component public class Census { private final Jobs jobs; private final Log log;"
            + " int pending;"
            + " public Census(Jobs jobs, Log log) { this.jobs = jobs; this.log = log; }"
            + " public synchronized void start(int items) { pending = items; jobs.resume(\"census\"); jobs.runNow(\"census\"); }"
            + " @Every(\"60s\") @Job(\"census\") synchronized void step() {"
            + "   if (pending == 0) { jobs.pause(\"census\"); log.add(\"idle\"); } else { log.add(\"step\" + pending--); } } }";

    /** A periodic send and a manual one for one customer, never both at once. */
    private static final String BATCH = IMPORTS + "@Component public class Batch { private final Log log;"
            + " public Batch(Log log) { this.log = log; }"
            + " @Every(\"10m\") @Lock(\"send\") void sendDue() { log.add(\"batch\"); } }";

    private static final String SYNC = IMPORTS + "@Job(\"sync\") @Lock(\"send\") public class Sync extends OneShot<String> {"
            + " private final Log log;"
            + " public Sync(Log log) { this.log = log; }"
            + " public void run(String customer) { log.add(\"sync:\" + customer); } }";

    private static final String ONLY_ON_POSTGRES = IMPORTS + "@Component @When(profile = \"postgres\") public class Partitions {"
            + " private final Log log;"
            + " public Partitions(Log log) { this.log = log; }"
            + " @Daily(\"02:30\") @AtStartup void maintain() { log.add(\"partitions\"); } }";

    @Test void inADatabaseWhatWasScheduledAndPausedOutlivesARestart() throws Exception {
        Compile compiled = new Compile(dir.resolve("db")).sources("t",
                IMPORTS + "@App @Use({Scheduler.class, Database.class}) public class Main { }",
                LOG, DATABASE, CENSUS, BATCH, SYNC, ONLY_ON_POSTGRES).expectSuccess();
        String url = "jdbc:h2:mem:app" + System.nanoTime() + ";DB_CLOSE_DELAY=-1";
        try (Container app = compiled.app("t.MainWiring").property("scheduler.manual", "true").property("db.url", url).property("scheduler.store", "database").start()) {
            Jobs jobs = app.get(Jobs.class);
            assertEquals(List.of("batch.send-due", "census", "sync"), jobs.list().stream().map(JobInfo::name).sorted().toList(),
                    "the other profile's job is not there");
            jobs.advance(Duration.ofMinutes(5));
            assertTrue(((String) compiled.value(app, "t.Log")).contains("idle"));
            jobs.advance(Duration.ofMinutes(5));
            assertEquals("batch", compiled.value(app, "t.Log"), "census paused itself");
            later(app, compiled, "t.Sync", "customer-7");
        }
        try (Container app = compiled.app("t.MainWiring").property("scheduler.manual", "true").property("db.url", url).property("scheduler.store", "database").start()) {
            Jobs jobs = app.get(Jobs.class);
            assertTrue(jobs.list().stream().filter(j -> j.name().equals("census")).findFirst().orElseThrow().paused());
            jobs.advance(Duration.ofHours(1));
            String log = (String) compiled.value(app, "t.Log");
            assertTrue(log.contains("sync:customer-7") && !log.contains("idle"), log);
        }
    }

    @SuppressWarnings("unchecked")
    private static void later(Container app, Compile compiled, String job, String data) throws Exception {
        OneShot<String> oneShot = (OneShot<String>) app.get(compiled.type(job));
        oneShot.in(data, Duration.ofMinutes(30), data);
    }

    private static final String CLOSED = IMPORTS + "@Component public class CompanyClosed implements DaysOff {"
            + " public boolean includes(java.time.LocalDate day) { return day.getDayOfWeek() == MONDAY; } }";

    private static final String SHOP = IMPORTS + "@Component public class Shop { private final Log log;"
            + " public Shop(Log log) { this.log = log; }"
            + " @Daily(\"09:00\") @Except(CompanyClosed.class) @Priority(Priority.HIGH) void open() { log.add(\"open\"); }"
            + " @On void done(JobSucceeded e) { log.add(\"done:\" + e.name() + e.key()); } }";

    private static final String REPORT = IMPORTS + "@Job(\"report\") @SkipMissed @Priority(Priority.LOW) public class Report extends OneShot<String> {"
            + " private final Log log;"
            + " public Report(Log log) { this.log = log; }"
            + " public void run(String customer) { log.add(\"report:\" + customer); } }";

    @SuppressWarnings("unchecked")
    @Test void daysOffPrioritiesSuccessAndASchedulePerCustomer() throws Exception {
        Compile compiled = new Compile(dir.resolve("shop")).sources("t", IMPORTS + "@App @Use(Scheduler.class) public class Main { }",
                LOG, CLOSED, SHOP, REPORT).expectSuccess();
        try (Container app = compiled.app("t.MainWiring").property("scheduler.manual", "true").property("scheduler.zone", "UTC").start()) {
            Jobs jobs = app.get(Jobs.class);
            assertTrue(jobs.list().stream().anyMatch(j -> "daily 09:00 except company-closed".equals(j.schedule())), jobs.list().toString());
            ((OneShot<String>) app.get(compiled.type("t.Report"))).repeat("ann", "weekly wed 10:00 in Europe/Rome except company-closed", "ann");
            jobs.advance(Duration.ofDays(14));
            String log = (String) compiled.value(app, "t.Log");
            assertEquals(12, Pattern.compile("(^| )open").matcher(log).results().count(), "two Mondays are left out: " + log);
            assertEquals(12, Pattern.compile("done:shop.open").matcher(log).results().count(), log);
            assertEquals(2, Pattern.compile("report:ann done:reportann").matcher(log).results().count(), log);
        }
    }

    private void fails(String message, String... sources) throws IOException {
        List<String> all = new ArrayList<>(List.of(IMPORTS + "@App @Use(Scheduler.class) public class Main { }"));
        for (String source : sources) all.add(IMPORTS + source);
        Compile c = new Compile(dir.resolve(String.valueOf(System.nanoTime()))).sources("t", all.toArray(String[]::new));
        assertFalse(c.ok, "expected a failed build: " + message);
        assertTrue(c.errors().contains(message), () -> "expected '" + message + "' in:\n" + c.errors());
    }

    private static String job(String annotations) {
        return "@Component public class J { " + annotations + " void run() { } }";
    }

    /** The nearest schedule counts, also from an interface. */
    @Test void aScheduleIsInheritedOnce() throws Exception {
        Compile c = new Compile(dir.resolve("inherited")).sources("t", IMPORTS + "@App @Use(Scheduler.class) public class Main { }",
                IMPORTS + "public abstract class Base { @Every(\"1m\") public void tick() { } @Every(\"1m\") public void tock() { } }",
                IMPORTS + "public interface Nightly { @Daily(\"03:00\") default void night() { } }",
                IMPORTS + "@Component public class Own extends Base implements Nightly { @Override @Every(\"2m\") public void tick() { } }").expectSuccess();
        String wiring = java.nio.file.Files.readString(c.out.resolve("t/MainWiring.java"));
        for (String job : List.of("\"own.tick\", \"every 2m\"", "\"own.tock\", \"every 1m\"", "\"own.night\", \"daily 03:00\"")) {
            assertTrue(wiring.contains("component.repeat(" + job), job + " in " + wiring);
        }
        assertEquals(4, wiring.split("component\\.repeat\\(").length);
    }

    @Test void mistakesDoNotBuild() throws IOException {
        fails("'25:00' is not a time", job("@Daily(\"25:00\")"));
        fails("'10' is not a duration", job("@Every(\"10\")"));
        fails("not a day of every month", job("@Monthly(day = 31, at = \"00:00\")"));
        fails("never happens", job("@Cron(\"0 0 0 31 2 ?\")"));
        fails("one schedule to a method", job("@Daily(\"03:00\") @Every(\"1h\")"));
        fails("does nothing without a schedule", job("@Retry(times = 3)"));
        fails("@Overlap and @Lock do not go together", job("@Every(\"1h\") @Overlap @Lock(\"x\")"));
        fails("'soon' is not a duration", job("@Every(\"1h\") @Timeout(\"soon\")"));
        fails("Closed is not a @Component", job("@Daily(\"09:00\") @Except(Closed.class)"),
                "public class Closed implements DaysOff { public boolean includes(java.time.LocalDate day) { return false; } }");
        fails("@Except names no days off", job("@Daily(\"09:00\") @Except({})"));
        fails("does nothing without a schedule", job("@Priority(Priority.HIGH)"));
        fails("cannot name a job", job("@Every(\"1h\") @Job(\"a b\")"));
        fails("takes no parameters", "@Component public class J { @Every(\"1h\") void run(int n) { } }");
        fails("make it public", "@Component public class J { @Every(\"1h\") private void run() { } }");
        fails("J is not a @Component", "public class J { @Every(\"1h\") void run() { } }");
        fails("two jobs are named same", job("@Every(\"1h\") @Job(\"same\")"),
                "@Component public class K { @Every(\"1h\") @Job(\"same\") void run() { } }");
        fails("Wrap a list or a map in a record", "@Job public class J extends OneShot<List<String>> { public void run(List<String> l) { } }");
    }

    @Test void jobsWithoutTheSchedulerDoNotBuild() throws IOException {
        Compile c = new Compile(dir.resolve("unused")).sources("t", "@App public class Main { }", IMPORTS + job("@Every(\"1h\")"));
        assertFalse(c.ok);
        assertTrue(c.errors().contains("add @Use(Scheduler.class)"), c.errors());
    }
}
