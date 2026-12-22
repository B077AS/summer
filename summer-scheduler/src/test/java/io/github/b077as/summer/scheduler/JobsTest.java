package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class JobsTest {
    public JobsTest() { }

    /** Empty, and its own for each call. {@link H2JobsTest} and {@link PostgresJobsTest} run everything again on a database. */
    protected JobStore store() { return new MemoryJobStore(); }

    public record Closure(String pem, int attempt) { }

    /** A one-off job whose work each test supplies. */
    static final class Probe extends OneShot<Closure> {
        final List<Closure> seen = new CopyOnWriteArrayList<>();
        volatile Consumer<Closure> work = c -> { };

        @Override public void run(Closure c) {
            seen.add(c);
            work.accept(c);
        }
    }

    private final List<Container> containers = new ArrayList<>();
    private final List<JobRunner> runners = new ArrayList<>();
    private final Probe probe = new Probe();
    private Jobs jobs;

    @AfterEach void close() { containers.forEach(Container::close); }

    Jobs start(JobStore store, Consumer<JobRunner> define, String... args) {
        Jobs[] made = new Jobs[1];
        containers.add(Summer.run(c -> {
            made[0] = new Jobs(store, c.settings(), c.events(), Optional.empty());
            JobRunner runner = new JobRunner(made[0]);
            runners.add(runner);
            define.accept(runner);
            c.onStart("jobs", runner::start);
            c.add("jobRunner", runner);
            c.onStop(runner, runner::stop);
        }, args));
        return made[0];
    }

    Jobs manual(JobStore store, Consumer<JobRunner> define) {
        return start(store, define, "--scheduler.manual=true", "--scheduler.zone=UTC");
    }

    private void probe(JobRunner runner, JobOptions options) { runner.oneShot("close", Closure.class, options, probe); }

    private static void minutes(Jobs jobs, int minutes) { jobs.advance(Duration.ofMinutes(minutes)); }

    @Test void repeatingJobRunsOnItsGrid() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("tick", "every 10m", JobOptions.NONE, runs::incrementAndGet));
        jobs.advance(Duration.ZERO);
        assertEquals(1, runs.get(), "at once");
        minutes(jobs, 9);
        assertEquals(1, runs.get());
        minutes(jobs, 21);
        assertEquals(4, runs.get());
        JobInfo info = jobs.list().getFirst();
        assertEquals("every 10m", info.schedule());
        assertEquals(1, info.waiting());
        assertEquals(null, info.lastError());
    }

    @Test void pauseResumeAndRunNow() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("tick", "every 10m", JobOptions.NONE, runs::incrementAndGet));
        jobs.pause("tick");
        minutes(jobs, 60);
        assertEquals(0, runs.get());
        jobs.runNow("tick");
        jobs.runNow("tick");
        jobs.advance(Duration.ZERO);
        assertEquals(1, runs.get(), "one run, which also serves the time that was pending");
        assertTrue(jobs.list().getFirst().paused());
        jobs.resume("tick");
        minutes(jobs, 10);
        assertEquals(2, runs.get());
        assertThrows(IllegalArgumentException.class, () -> jobs.pause("nothing"));
    }

    @Test void oneOffJobsReplaceCancelAndKeepTheirData() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        probe.in("a", Duration.ofHours(24), new Closure("a", 1));
        probe.in("a", Duration.ofHours(2), new Closure("a", 2));
        probe.in("b", Duration.ofHours(1), new Closure("b", 1));
        assertTrue(probe.cancel("b"));
        assertFalse(probe.cancel("b"));
        assertEquals(Optional.of(JobState.WAITING), probe.state("a"));
        assertEquals(Optional.empty(), probe.state("b"));
        minutes(jobs, 119);
        assertEquals(List.of(), probe.seen);
        minutes(jobs, 1);
        assertEquals(List.of(new Closure("a", 2)), probe.seen);
        assertEquals(Optional.empty(), probe.state("a"), "done is gone");

        assertTrue(probe.now("c", new Closure("c", 1)));
        assertFalse(probe.now("c", new Closure("c", 2)), "already waiting");
        jobs.advance(Duration.ZERO);
        assertEquals(new Closure("c", 1), probe.seen.getLast());
        assertThrows(IllegalArgumentException.class, () -> probe.now(" ", new Closure("", 0)));
    }

    @Test void retriesWaitTwiceAsLongThenStayFailed() {
        AtomicInteger fail = new AtomicInteger(100);
        jobs = manual(store(), r -> probe(r, JobOptions.NONE.retry(2, "30s")));
        probe.work = c -> { if (fail.getAndDecrement() > 0) throw new IllegalStateException("PEL is down"); };
        probe.now("a", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        assertEquals(1, probe.seen.size());
        jobs.advance(Duration.ofSeconds(29));
        assertEquals(1, probe.seen.size());
        jobs.advance(Duration.ofSeconds(1));
        assertEquals(2, probe.seen.size());
        jobs.advance(Duration.ofSeconds(59));
        assertEquals(2, probe.seen.size());
        jobs.advance(Duration.ofSeconds(1));
        assertEquals(3, probe.seen.size());
        assertEquals(Optional.of(JobState.FAILED), probe.state("a"));
        JobInfo info = jobs.list().getFirst();
        assertEquals(1, info.failed());
        assertEquals("IllegalStateException: PEL is down", info.lastError());
        minutes(jobs, 600);
        assertEquals(3, probe.seen.size());

        fail.set(0);
        assertTrue(probe.now("a", new Closure("a", 2)), "a failed job can be asked for again");
        jobs.advance(Duration.ZERO);
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void failedRepeatingJobRetriesBeforeItsNextTime() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("report", "every 1h", JobOptions.NONE.retry(1, "1m"), () -> {
            if (runs.incrementAndGet() < 3) throw new IllegalStateException("no");
        }));
        jobs.advance(Duration.ZERO);
        minutes(jobs, 1);
        assertEquals(2, runs.get(), "retried");
        minutes(jobs, 58);
        assertEquals(2, runs.get());
        minutes(jobs, 2);
        assertEquals(3, runs.get(), "back on schedule once the retries are spent");
    }

    @Test void jobThatReschedulesItselfKeepsTheNewTime() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        probe.work = c -> {
            assertTrue(Run.stillMine());
            assertFalse(probe.now("a", c), "running counts as pending");
            if (c.attempt() < 3) probe.in("a", Duration.ofMinutes(5), new Closure("a", c.attempt() + 1));
        };
        probe.now("a", new Closure("a", 1));
        minutes(jobs, 30);
        assertEquals(List.of(1, 2, 3), probe.seen.stream().map(Closure::attempt).toList());
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void cancelDuringARunStopsTheRetry() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE.retry(5, "1s")));
        probe.work = c -> {
            assertTrue(probe.cancel("a"));
            throw new IllegalStateException("no");
        };
        probe.now("a", new Closure("a", 1));
        minutes(jobs, 10);
        assertEquals(1, probe.seen.size());
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void stateSurvivesInTheStore() {
        JobStore store = store();
        AtomicInteger runs = new AtomicInteger();
        Task count = runs::incrementAndGet;
        jobs = manual(store, r -> r.repeat("old-name", "daily 03:00", JobOptions.NONE, count));
        jobs.pause("old-name");
        containers.removeLast().close();

        jobs = manual(store, r -> r.repeat("new-name", "daily 03:00", JobOptions.NONE.formerly("old-name"), count));
        assertTrue(jobs.list().getFirst().paused(), "a pause outlives a restart and a rename");
        jobs.resume("new-name");
        jobs.advance(Duration.ofDays(1));
        assertEquals(1, runs.get());
        containers.removeLast().close();

        jobs = manual(store, r -> r.repeat("new-name", "daily 04:00", JobOptions.NONE, count));
        assertEquals("daily 04:00", jobs.list().getFirst().schedule());
        assertTrue(jobs.list().getFirst().next().toString().contains("T04:00"), "a changed schedule applies");
    }

    @Test void configurationOverridesTheCode() {
        AtomicInteger runs = new AtomicInteger();
        jobs = start(store(), r -> {
            r.repeat("a.send-pending", "daily 03:00", JobOptions.NONE, runs::incrementAndGet);
            r.repeat("off", "every 1s", JobOptions.NONE, runs::incrementAndGet);
        }, "--scheduler.manual=true", "--scheduler.jobs.a.send-pending.schedule=every 1h", "--scheduler.jobs.off.enabled=false");
        assertEquals(List.of("every 1h"), jobs.list().stream().map(JobInfo::schedule).toList());
        jobs.advance(Duration.ZERO);
        assertEquals(1, runs.get());
    }

    @Test void aDeadInstancesJobIsTakenOverAndItCanNoLongerWrite() {
        JobStore store = store();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        probe.now("a", new Closure("a", 1));
        probe.work = c -> {
            // while this runs, another instance takes the row, as if our lease had run out
            Draft draft = new Draft(store.read("close", "a").orElseThrow());
            draft.owner = "someone else";
            draft.leaseUntil = store.now().plus(Duration.ofMinutes(1));
            assertTrue(store.replace(draft.row()));
            assertFalse(Run.stillMine());
        };
        jobs.advance(Duration.ZERO);
        assertEquals("someone else", store.read("close", "a").orElseThrow().owner(), "the late instance left it alone");
        probe.work = c -> { };
        jobs.advance(Duration.ofSeconds(30));
        assertEquals(1, probe.seen.size(), "leased to the other");
        minutes(jobs, 2);
        assertEquals(2, probe.seen.size(), "the other one died too");
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void twoInstancesRunEachJobOnceAndRespectLocks() throws Exception {
        JobStore store = store();
        Map<String, AtomicInteger> times = new ConcurrentHashMap<>();
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(40);
        Consumer<Closure> work = c -> {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            sleep(2);
            inside.decrementAndGet();
            times.computeIfAbsent(c.pem(), k -> new AtomicInteger()).incrementAndGet();
            done.countDown();
        };
        probe.work = work;
        Probe other = new Probe();
        other.work = work;
        start(store, r -> probe(r, JobOptions.NONE.lock("pel")), "--scheduler.poll=20ms");
        start(store, r -> r.oneShot("close", Closure.class, JobOptions.NONE.lock("pel"), other), "--scheduler.poll=20ms");
        for (int i = 0; i < 40; i++) probe.now(i, new Closure("" + i, 1));
        assertTrue(done.await(20, TimeUnit.SECONDS), "left: " + done.getCount());
        Thread.sleep(100);
        assertEquals(40, times.size());
        assertTrue(times.values().stream().allMatch(n -> n.get() == 1), times.toString());
        assertEquals(1, most.get(), "one lock, one at a time");
    }

    @Test void aJobNeverRunsTwiceAtOnceUnlessToldTo() throws Exception {
        for (JobOptions options : new JobOptions[] {JobOptions.NONE, JobOptions.NONE.overlap()}) {
            AtomicInteger inside = new AtomicInteger();
            AtomicInteger most = new AtomicInteger();
            Jobs live = start(store(), r -> r.repeat("slow", "daily 03:00", options, () -> {
                most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                sleep(300);
                inside.decrementAndGet();
            }), "--scheduler.poll=10ms");
            live.runNow("slow");
            Thread.sleep(100);
            live.runNow("slow");
            Thread.sleep(700);
            assertEquals(options.overlapping() ? 2 : 1, most.get());
            containers.removeLast().close();
        }
    }

    @Test void timeoutInterruptsAndFails() throws Exception {
        start(store(), r -> probe(r, JobOptions.NONE.timeout("100ms")), "--scheduler.poll=10ms");
        probe.work = c -> sleep(10_000);
        probe.now("a", new Closure("a", 1));
        await(() -> probe.state("a").equals(Optional.of(JobState.FAILED)));
    }

    @Test void shutdownInterruptsWhatDoesNotEndAndLeavesItToRunAgain() throws Exception {
        JobStore store = store();
        start(store, r -> probe(r, JobOptions.NONE), "--scheduler.poll=10ms", "--scheduler.shutdown-wait=50ms");
        CountDownLatch running = new CountDownLatch(1);
        probe.work = c -> {
            running.countDown();
            sleep(10_000);
        };
        probe.now("a", new Closure("a", 1));
        assertTrue(running.await(5, TimeUnit.SECONDS));
        assertDoesNotThrow(() -> containers.removeLast().close());
        JobRow row = store.read("close", "a").orElseThrow();
        assertEquals(null, row.owner());
        assertEquals(0, row.attempts());
        assertTrue(row.due() != null);
    }

    /** What an instance sees when another wrote between its read and its write: the old row, once. */
    static final class Behind implements JobStore {
        private final JobStore real;
        volatile List<JobRow> due;
        volatile JobRow row;

        Behind(JobStore real) { this.real = real; }

        @Override public Optional<JobRow> read(String name, String key) {
            JobRow old = row;
            if (old != null && old.name().equals(name) && old.key().equals(key)) {
                row = null;
                return Optional.of(old);
            }
            return real.read(name, key);
        }

        @Override public List<JobRow> due(Collection<String> names, Instant now, int limit) {
            List<JobRow> old = due;
            due = null;
            return old != null ? old : real.due(names, now, limit);
        }

        @Override public Instant now() { return real.now(); }
        @Override public boolean insert(JobRow r) { return real.insert(r); }
        @Override public boolean replace(JobRow r) { return real.replace(r); }
        @Override public boolean delete(JobRow r) { return real.delete(r); }
        @Override public List<JobRow> controls(Collection<String> names) { return real.controls(names); }
        @Override public Optional<Instant> nextDue(Collection<String> names, Instant now) { return real.nextDue(names, now); }
        @Override public List<JobRow> rows(String name) { return real.rows(name); }
        @Override public void rename(String from, String to) { real.rename(from, to); }
    }

    @Test void anInstanceThatReadTooEarlyDoesNotRunItAgain() {
        JobStore store = store();
        Behind view = new Behind(store);
        AtomicInteger runs = new AtomicInteger();
        Jobs first = manual(store, r -> r.repeat("tick", "every 10m", JobOptions.NONE, runs::incrementAndGet));
        Jobs second = manual(view, r -> r.repeat("tick", "every 10m", JobOptions.NONE, runs::incrementAndGet));
        view.due = store.due(List.of("tick"), Instant.now().plusSeconds(3600), 10);
        assertEquals(1, view.due.size());
        first.advance(Duration.ZERO);
        second.advance(Duration.ZERO);
        assertEquals(1, runs.get());
    }

    @Test void anInstanceThatReadTooEarlyDoesNotGetTheLock() {
        JobStore store = store();
        Behind view = new Behind(store);
        Probe other = new Probe();
        Jobs first = manual(store, r -> probe(r, JobOptions.NONE.lock("pel")));
        Jobs second = manual(view, r -> r.oneShot("other", Closure.class, JobOptions.NONE.lock("pel"), other));
        probe.now("1", new Closure("1", 1));
        first.advance(Duration.ZERO);
        JobRow free = store.read("#lock", "pel").orElseThrow();   // as the second instance last saw it

        other.now("2", new Closure("2", 1));
        probe.work = c -> {
            view.row = free;
            second.advance(Duration.ZERO);
            assertEquals(List.of(), other.seen, "the first one holds the lock");
        };
        probe.now("3", new Closure("3", 1));
        first.advance(Duration.ZERO);
        assertEquals(null, first.list().getFirst().lastError());
        second.advance(Duration.ZERO);
        assertEquals(1, other.seen.size());
    }

    private static void await(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < end, "it never happened");
            Thread.sleep(10);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException("interrupted", e);
        }
    }
}
