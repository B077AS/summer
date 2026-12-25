package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import io.github.b077as.summer.core.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    // ------------------------------------------------------------------ in a transaction

    private void waitFor(int runs) {
        long end = System.nanoTime() + 5_000_000_000L;
        while (probe.seen.size() < runs && System.nanoTime() < end) pause(10);
        assertEquals(runs, probe.seen.size(), probe.seen.toString());
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The scheduler looks once an hour here: what wakes it is the commit, and a wake-up before that would be wasted. */
    @Test void aJobOfATransactionStartsRightAfterTheCommit() {
        jobs = start(store(), r -> probe(r, JobOptions.NONE), "--scheduler.poll=1h");
        pause(300);
        FakeTransaction.commit(tx -> {
            assertTrue(probe.now("a", new Closure("a", 1)));
            assertTrue(!probe.now("a", new Closure("a", 2)), "it waits already");
            assertEquals(Optional.of(JobState.WAITING), probe.state("a"), "the transaction sees it");
            Thread.sleep(400);
            assertEquals(List.of(), probe.seen, "not committed");
        });
        waitFor(1);
        FakeTransaction.commit(tx -> {
            probe.in("b", Duration.ZERO, new Closure("b", 1));
            Thread.sleep(300);
        });
        waitFor(2);
        assertEquals(List.of(new Closure("a", 1), new Closure("b", 1)), probe.seen);
    }

    @Test void whatIsRolledBackNeverWas() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        Instant tomorrow = jobs.now().plus(Duration.ofDays(1));
        probe.at("kept", tomorrow, new Closure("kept", 1));
        probe.at("cancelled", tomorrow, new Closure("cancelled", 1));
        FakeTransaction.rollback(tx -> {
            probe.now("a", new Closure("a", 1));
            probe.at("kept", jobs.now(), new Closure("kept", 2));
            assertTrue(probe.cancel("cancelled"));
            assertEquals(Optional.empty(), probe.state("cancelled"));
            assertTrue(!probe.cancel("cancelled"), "gone already");
            probe.repeat("r", "every 1h", new Closure("r", 1));
            jobs.pause("close");
        });
        assertEquals(Optional.empty(), probe.state("a"));
        assertEquals(Optional.empty(), probe.state("r"));
        assertFalse(jobs.list().getFirst().paused());
        jobs.advance(Duration.ofHours(23));
        assertEquals(List.of(), probe.seen);
        jobs.advance(Duration.ofHours(2));
        assertEquals(Set.of(new Closure("kept", 1), new Closure("cancelled", 1)), Set.copyOf(probe.seen));
        assertEquals(2, probe.seen.size());
    }

    @Test void theLastWordOfATransactionCounts() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        probe.at("a", jobs.now(), new Closure("a", 1));
        FakeTransaction.commit(tx -> {
            assertTrue(probe.cancel("a"));
            assertTrue(probe.now("a", new Closure("a", 2)));
            probe.at("b", jobs.now(), new Closure("b", 1));
            probe.at("b", jobs.now(), new Closure("b", 2));
            probe.now("c", new Closure("c", 1));
            assertTrue(probe.cancel("c"));
            probe.repeat("d", "every 1h", new Closure("d", 1));
            assertThrows(IllegalArgumentException.class, () -> probe.now(" ", new Closure("x", 1)), "at once, not at the commit");
            assertThrows(IllegalArgumentException.class, () -> probe.repeat("e", "every now and then", new Closure("x", 1)));
        });
        jobs.advance(Duration.ZERO);
        assertEquals(Set.of(new Closure("a", 2), new Closure("b", 2), new Closure("d", 1)), Set.copyOf(probe.seen));
        assertEquals(3, probe.seen.size());
    }

    /** The scheduler is busy looking all the time: it must not find the job in the moment between its two lines. */
    @Test void aJobCancelledInItsOwnTransactionNeverStarts() {
        jobs = start(store(), r -> probe(r, JobOptions.NONE), "--scheduler.poll=1ms");
        for (int i = 0; i < 10; i++) {
            String key = "k" + i;
            FakeTransaction.commit(tx -> {
                for (int j = 0; j < 20; j++) probe.now(key + "-" + j, new Closure(key, j));
                for (int j = 0; j < 20; j++) assertTrue(probe.cancel(key + "-" + j));
            });
        }
        pause(200);
        assertEquals(List.of(), probe.seen);
    }

    /** The same with a store that cannot take part, whose rows are written one by one after the commit. */
    @Test void norDoesItWithASlowStoreOfOnesOwn() {
        jobs = start(new MemoryJobStore() {
            @Override public synchronized boolean delete(JobRow row) {
                pause(50);
                return super.delete(row);
            }

            @Override public Optional<JobRow> read(String name, String key) {
                pause(5);       // unlocked, so that whoever else wants to look can
                return super.read(name, key);
            }
        }, r -> probe(r, JobOptions.NONE), "--scheduler.poll=1ms");
        for (int i = 0; i < 5; i++) {
            FakeTransaction.commit(tx -> {
                probe.now("a", new Closure("a", 1));
                assertTrue(probe.cancel("a"));
            });
        }
        pause(200);
        assertEquals(List.of(), probe.seen);
    }

    @Test void pausingAndRunningNowArePartOfATransaction() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("tick", "every 1h", JobOptions.NONE, runs::incrementAndGet));
        jobs.advance(Duration.ZERO);
        assertEquals(1, runs.get());
        FakeTransaction.rollback(tx -> jobs.runNow("tick"));
        jobs.advance(Duration.ZERO);
        assertEquals(1, runs.get());
        FakeTransaction.commit(tx -> {
            jobs.runNow("tick");
            jobs.pause("tick");
        });
        assertTrue(jobs.list().getFirst().paused());
        minutes(jobs, 90);
        assertEquals(2, runs.get(), "the run that was asked for, and none by the schedule");
        FakeTransaction.rollback(tx -> jobs.resume("tick"));
        assertTrue(jobs.list().getFirst().paused());
        FakeTransaction.commit(tx -> jobs.resume("tick"));
        assertFalse(jobs.list().getFirst().paused());
        jobs.advance(Duration.ZERO);
        assertEquals(3, runs.get());
    }

    /** One of its own inside another counts by itself, and at its own commit, whatever becomes of the one around it. */
    @Test void aTransactionInsideAnotherCountsByItself() {
        jobs = start(store(), r -> probe(r, JobOptions.NONE), "--scheduler.poll=1h");
        pause(300);
        FakeTransaction.rollback(outer -> {
            FakeTransaction.commit(inner -> probe.now("inner", new Closure("inner", 1)));
            waitFor(1);     // while the one around it is open
            probe.now("outer", new Closure("outer", 1));
        });
        pause(300);
        assertEquals(List.of(new Closure("inner", 1)), probe.seen);
        assertEquals(Optional.empty(), probe.state("outer"));
    }

    @Test void aTransactionThatOnlyReadsMayAskButNotChange() {
        JobStore store = store();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        probe.at("a", jobs.now().plus(Duration.ofDays(1)), new Closure("a", 1));
        FakeTransaction.readOnly(tx -> {
            assertEquals(Optional.of(JobState.WAITING), probe.state("a"));
            assertEquals(Optional.empty(), probe.state("b"));
            if (!(store instanceof MemoryJobStore)) assertThrows(IllegalStateException.class, () -> probe.now("b", new Closure("b", 1)));
        });
    }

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
                sleep(1000);
                inside.decrementAndGet();
            }), "--scheduler.poll=10ms");
            live.runNow("slow");
            await(() -> inside.get() == 1);
            live.runNow("slow");
            if (options.overlapping()) await(() -> most.get() == 2);
            else Thread.sleep(500);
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
        @Override public List<JobRow> rows(String name) {
            JobRow old = row;
            return real.rows(name).stream().map(r -> old != null && old.name().equals(name) && old.key().equals(r.key()) ? old : r).toList();
        }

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

    // ------------------------------------------------------------------ what once went wrong

    /** Cancelled and scheduled anew between another instance's look and its claim: that is another job, not the row it saw. */
    @Test void aKeyThatIsScheduledAnewIsNotTakenForTheOldOne() {
        JobStore store = store();
        Behind view = new Behind(store);
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        Probe other = new Probe();
        Jobs second = manual(view, r -> r.oneShot("close", Closure.class, JobOptions.NONE, other));
        probe.now("a", new Closure("a", 1));
        view.due = store.due(List.of("close"), Instant.now().plusSeconds(60), 10);
        assertEquals(1, view.due.size());
        probe.cancel("a");
        Instant tomorrow = jobs.now().plus(Duration.ofDays(1));
        probe.at("a", tomorrow, new Closure("a", 2));
        second.advance(Duration.ZERO);
        assertEquals(List.of(), other.seen, "it was cancelled");
        assertEquals(tomorrow, store.read("close", "a").orElseThrow().due());
        jobs.advance(Duration.ofDays(1));
        assertEquals(List.of(new Closure("a", 2)), probe.seen);
    }

    /** Taken over, ended there, scheduled again and running again: the late instance leaves the new run alone. */
    @Test void aLateInstanceDoesNotEndTheNextRunOfItsKey() {
        JobStore store = store();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        probe.now("a", new Closure("a", 1));
        probe.work = c -> {
            Shaky late = new Shaky(store);
            late.shift = Duration.ofMinutes(5);
            Probe other = new Probe();
            manual(late, r -> r.oneShot("close", Closure.class, JobOptions.NONE, other)).advance(Duration.ZERO);
            assertEquals(1, other.seen.size(), "taken over");
            assertTrue(other.now("a", new Closure("a", 2)));
            Draft draft = new Draft(store.read("close", "a").orElseThrow());
            draft.owner = "someone else";
            draft.leaseUntil = store.now().plus(Duration.ofMinutes(10));
            assertTrue(store.replace(draft.row()));
        };
        jobs.advance(Duration.ZERO);
        assertEquals(Optional.of("someone else"), store.read("close", "a").map(JobRow::owner));
    }

    /** As one by the schedule is, and like that not for ever; the schedule's own time stays. */
    @Test void aRunThatWasAskedForIsTakenOverWhenItsInstanceDies() {
        Shaky store = new Shaky(store());
        AtomicInteger runs = new AtomicInteger();
        AtomicBoolean dies = new AtomicBoolean(true);
        jobs = manual(store, r -> r.repeat("tick", "every 1d", JobOptions.NONE, () -> {
            if (runs.incrementAndGet() > 1 && dies.get()) store.broken = () -> new IllegalStateException("gone");
        }));
        jobs.advance(Duration.ZERO);
        Instant next = jobs.list().getFirst().next();
        jobs.runNow("tick");
        for (int i = 0; i < 12; i++) {
            try {
                minutes(jobs, 2);
            } catch (IllegalStateException gone) {
                store.broken = null;
            }
        }
        assertEquals(1 + 6, runs.get());
        assertEquals(next, jobs.list().getFirst().next());

        jobs.runNow("tick");
        assertThrows(IllegalStateException.class, () -> jobs.advance(Duration.ZERO));
        store.broken = null;
        dies.set(false);
        minutes(jobs, 5);
        assertEquals(1 + 6 + 2, runs.get(), "once more, and it is done");
        assertEquals(next, jobs.list().getFirst().next());
    }

    @Test void asManyAtOnceAsThereAreIsNotTooMany() throws Exception {
        start(store(), r -> probe(r, JobOptions.NONE), "--scheduler.max-running=" + Integer.MAX_VALUE);
        for (int i = 0; i < 3; i++) probe.now(i, new Closure("" + i, 1));
        await(() -> probe.seen.size() == 3);
    }

    @Test void daysOffThatCannotBeToldDoNotStopTheStart() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> {
            r.daysOff("odd", day -> { throw new IllegalStateException("the calendar is away"); });
            r.repeat("shop", "daily 09:00 except odd", JobOptions.NONE, runs::incrementAndGet);
        });
        jobs.advance(Duration.ofDays(3));
        assertEquals(3, runs.get());
    }

    @Test void aScheduleTooLongToKeepIsRefusedAsWrittenOut() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        StringBuilder times = new StringBuilder("daily 0:00");
        for (int i = 1; i < 95; i++) times.append(',').append(i / 60).append(':').append(i % 60 < 10 ? "0" : "").append(i % 60);
        assertTrue(times.length() <= 500);
        assertThrows(IllegalArgumentException.class, () -> probe.repeat("a", times.toString(), new Closure("a", 1)));
    }

    @Test void theAttemptsOfAnOverlappingJobAreNotAddedUp() {
        List<Integer> attempts = new ArrayList<>();
        try (Jobs own = Jobs.builder().store(store()).set("scheduler.manual", "true").onFailure(e -> attempts.add(e.attempt()))
                .repeat("tick", "every 1h", JobOptions.NONE.overlap(), () -> { throw new IllegalStateException("no"); }).start()) {
            own.advance(Duration.ofHours(2));
        }
        assertEquals(List.of(1, 1, 1), attempts, "none is a second try of another");
    }


    private Instant begin;

    @Test void aRetryDoesNotMoveTheGrid() {
        List<Long> ran = new ArrayList<>();
        AtomicInteger fail = new AtomicInteger(2);
        Jobs[] self = new Jobs[1];
        self[0] = jobs = manual(store(), r -> r.repeat("tick", "every 10m", JobOptions.NONE.retry(3, "30s"), () -> {
            ran.add(Duration.between(begin, self[0].now()).toSeconds());
            if (fail.getAndDecrement() > 0) throw new IllegalStateException("no");
        }));
        begin = jobs.now();
        minutes(jobs, 30);
        assertEquals(List.of(0L, 30L, 90L, 600L, 1200L, 1800L), ran);
    }

    @Test void runningNowInsteadOfARetryUsesTheRetryUp() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("tick", "every 1h", JobOptions.NONE.retry(3, "5m"), () -> {
            if (runs.incrementAndGet() == 1) throw new IllegalStateException("no");
        }));
        jobs.advance(Duration.ZERO);
        jobs.runNow("tick");
        minutes(jobs, 59);
        assertEquals(2, runs.get(), "it succeeded: nothing is left to retry");
        minutes(jobs, 1);
        assertEquals(3, runs.get());
    }

    @Test void anInstanceThatStartsDuringALongRunDoesNotCostTheNextOne() {
        for (String after : new String[] {"daily 03:00", "daily 04:00"}) {
            JobStore store = store();
            List<Instant> ran = new ArrayList<>();
            Jobs[] self = new Jobs[1];
            self[0] = jobs = manual(store, r -> r.repeat("nightly", "daily 03:00", JobOptions.NONE.skipMissed(), () -> {
                ran.add(self[0].now());
                // a rolling update while the job runs: two minutes in, another instance starts
                Shaky late = new Shaky(store);
                late.shift = Duration.between(store.now(), self[0].now().plusSeconds(120));
                manual(late, r2 -> r2.repeat("nightly", after, JobOptions.NONE.skipMissed(), () -> { }));
            }));
            jobs.advance(Duration.ofDays(1));
            List<String> at = ran.stream().map(i -> i.toString().substring(11, 16)).toList();
            assertEquals(after.equals("daily 03:00") ? List.of("03:00") : List.of("03:00", "04:00"), at, "what the new instance says counts");
            Instant next = store.read("nightly", "").orElseThrow().due();
            assertTrue(Duration.between(ran.getLast(), next).toHours() <= 25, after + ": from " + ran + " to " + next);
        }
    }

    @Test void cancelledDuringARunThatShutdownCutsShortLeavesNothing() throws Exception {
        JobStore store = store();
        start(store, r -> probe(r, JobOptions.NONE), "--scheduler.poll=10ms", "--scheduler.shutdown-wait=50ms");
        CountDownLatch cancelled = new CountDownLatch(1);
        probe.work = c -> {
            probe.cancel("a");
            cancelled.countDown();
            sleep(10_000);
        };
        probe.now("a", new Closure("a", 1));
        assertTrue(cancelled.await(5, TimeUnit.SECONDS));
        containers.removeLast().close();
        assertEquals(Optional.empty(), store.read("close", "a"));
    }

    @Test void whateverAnExceptionSaysItIsRecorded() {
        Throwable silent = new RuntimeException() {
            private static final long serialVersionUID = 1L;
            @Override public String getMessage() { throw new IllegalStateException("even this"); }
        };
        for (Throwable t : new Throwable[] {new IllegalStateException("bytes \0 in it"), new IllegalStateException("half \ud83d"),
                new IllegalStateException("x".repeat(976) + "\ud83d\ude00".repeat(20)), new StackOverflowError(), silent}) {
            jobs = manual(store(), r -> probe(r, JobOptions.NONE));
            probe.seen.clear();
            probe.work = c -> { Shaky.<RuntimeException>sneak(t); };
            probe.now("a", new Closure("a", 1));
            minutes(jobs, 60);
            assertEquals(1, probe.seen.size());
            assertEquals(Optional.of(JobState.FAILED), probe.state("a"));
        }
    }

    @Test void aFinishedRunIsNotRepeatedBecauseTheStoreWasAwayAMoment() throws Exception {
        Shaky store = new Shaky(store());
        start(store, r -> probe(r, JobOptions.NONE), "--scheduler.poll=20ms", "--scheduler.lease=3s");
        probe.work = c -> store.broken = () -> new IllegalStateException("connection refused");
        probe.now("a", new Closure("a", 1));
        await(() -> store.broken != null);
        Thread.sleep(500);
        store.broken = null;
        await(() -> probe.state("a").isEmpty());
        Thread.sleep(300);
        assertEquals(1, probe.seen.size());
    }

    @Test void moreJobsThanMayRunAtOnceFollowOneAnotherWithoutWaitingForThePoll() throws Exception {
        CountDownLatch done = new CountDownLatch(300);
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Jobs live = start(store(), r -> probe(r, JobOptions.NONE), "--scheduler.max-running=20", "--scheduler.poll=1h");
        probe.work = c -> {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            inside.decrementAndGet();
            done.countDown();
        };
        live.pause("close");
        for (int i = 0; i < 300; i++) probe.now(i, new Closure("" + i, 1));
        live.resume("close");
        assertTrue(done.await(15, TimeUnit.SECONDS), "left: " + done.getCount());
        assertTrue(most.get() <= 20, "at once: " + most);
    }

    @Test void theSchedulerOutlivesAnErrorInTheStore() throws Exception {
        Shaky store = new Shaky(store());
        start(store, r -> probe(r, JobOptions.NONE), "--scheduler.poll=20ms", "--scheduler.lease=600ms");
        store.broken = () -> new NoClassDefFoundError("a driver, half there");
        Thread.sleep(300);
        store.broken = null;
        CountDownLatch ran = new CountDownLatch(1);
        AtomicInteger mine = new AtomicInteger();
        probe.work = c -> {
            sleep(1500);
            if (Run.stillMine()) mine.incrementAndGet();
            ran.countDown();
        };
        probe.now("a", new Closure("a", 1));
        assertTrue(ran.await(5, TimeUnit.SECONDS), "the dispatcher may not die");
        assertEquals(1, mine.get(), "nor may the renewal of leases");
    }

    @Test void stillMineAnswersWhenTheStoreDoesNot() {
        Shaky store = new Shaky(store());
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        List<Boolean> mine = new ArrayList<>();
        probe.work = c -> {
            store.broken = () -> new IllegalStateException("connection refused");
            try {
                mine.add(Run.stillMine());
            } finally {
                store.broken = null;
            }
        };
        probe.now("a", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        assertEquals(List.of(true), mine, "the lease has not run out");
    }

    @Test void losingTheLockIsLosingTheJob() {
        JobStore store = store();
        jobs = manual(store, r -> probe(r, JobOptions.NONE.lock("pel")));
        List<Boolean> mine = new ArrayList<>();
        probe.work = c -> {
            mine.add(Run.stillMine());
            Draft draft = new Draft(store.read("#lock", "pel").orElseThrow());
            draft.owner = "someone else";
            draft.leaseUntil = store.now().plus(Duration.ofMinutes(1));
            assertTrue(store.replace(draft.row()));
            mine.add(Run.stillMine());
        };
        probe.now("a", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        assertEquals(List.of(true, false), mine);
    }

    /** A laptop that slept, or a long pause: every lease is over, but the runs are still ours. */
    @Test void aClockThatJumpsDoesNotLetTwoOfOurOwnJobsShareALock() throws Exception {
        Shaky store = new Shaky(store());
        AtomicInteger inside = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        CountDownLatch both = new CountDownLatch(2);
        CountDownLatch first = new CountDownLatch(1);
        start(store, r -> probe(r, JobOptions.NONE.lock("pel")), "--scheduler.poll=20ms");
        probe.work = c -> {
            most.accumulateAndGet(inside.incrementAndGet(), Math::max);
            first.countDown();
            sleep(600);
            inside.decrementAndGet();
            both.countDown();
        };
        probe.now("a", new Closure("a", 1));
        assertTrue(first.await(5, TimeUnit.SECONDS));
        probe.now("b", new Closure("b", 1));
        store.shift = Duration.ofHours(8);
        assertTrue(both.await(10, TimeUnit.SECONDS));
        assertEquals(1, most.get());
        assertEquals(2, probe.seen.size());
    }

    @Test void jobsThatKeepEveryProcessorBusyDoNotStopTheScheduler() throws Exception {
        AtomicBoolean stop = new AtomicBoolean();
        AtomicInteger spinning = new AtomicInteger();
        JobStore store = store();
        start(store, r -> probe(r, JobOptions.NONE), "--scheduler.poll=20ms");
        probe.work = c -> {
            spinning.incrementAndGet();
            while (!stop.get()) Thread.onSpinWait();
        };
        int cpus = Runtime.getRuntime().availableProcessors();
        try {
            for (int i = 0; i < cpus; i++) probe.now("spin" + i, new Closure("s", 1));
            await(() -> spinning.get() == cpus);
            probe.now("late", new Closure("late", 1));
            await(() -> store.read("close", "late").map(row -> row.owner() != null).orElse(true));
        } finally {
            stop.set(true);
        }
    }

    @Test void resumingAJobThatSkipsMissedTimesDoesNotRunIt() {
        AtomicInteger runs = new AtomicInteger();
        jobs = manual(store(), r -> r.repeat("nightly", "daily 03:00", JobOptions.NONE.skipMissed(), runs::incrementAndGet));
        jobs.pause("nightly");
        jobs.advance(Duration.ofDays(3));
        jobs.resume("nightly");
        jobs.advance(Duration.ZERO);
        assertEquals(0, runs.get());
        jobs.advance(Duration.ofDays(1));
        assertEquals(1, runs.get());
    }

    @Test void aTimeoutOfCenturiesDoesNotHangTheJob() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE.timeout("200000d")));
        probe.now("a", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        assertEquals(1, probe.seen.size());
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void aRunLeavesNoAlarmBehind() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE.timeout("1h")));
        for (int i = 0; i < 20; i++) probe.now(i, new Closure("" + i, 1));
        jobs.advance(Duration.ZERO);
        assertEquals(20, probe.seen.size());
        assertEquals(0, jobs.timer.getQueue().size(), "or each would hold its job's data for an hour");
    }

    @Test void settingsThatWouldStopTheSchedulerAreRefused() {
        for (String bad : new String[] {"max-running=0", "poll=0s", "lease=0s", "lease=-1m", "shutdown-wait=PT-1S", "zone=Europe/Atlantis",
                "max-running=many"}) {
            RuntimeException e = assertThrows(RuntimeException.class, () -> start(store(), r -> { }, "--scheduler." + bad), bad);
            assertTrue(e.toString().contains("scheduler." + bad.substring(0, bad.indexOf('='))), bad + ": " + e);
        }
    }

    // ------------------------------------------------------------------ a schedule for each key

    /** Runs of the probe with the time of each. */
    private List<String> record() {
        List<String> ran = new CopyOnWriteArrayList<>();
        probe.work = c -> ran.add(c.pem() + c.attempt() + "@" + jobs.now().toString().substring(11, 16));
        return ran;
    }

    @Test void eachKeyRepeatsByItsOwnSchedule() {
        JobStore store = store();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        probe.repeat("ann", "daily 08:00", new Closure("ann", 1));
        probe.repeat("bob", "daily 08:00 in America/New_York", new Closure("bob", 1));
        probe.in("once", Duration.ofHours(1), new Closure("once", 1));
        assertThrows(IllegalArgumentException.class, () -> probe.repeat("x", "daily 8", new Closure("x", 1)));
        assertThrows(IllegalArgumentException.class, () -> probe.repeat("x", "daily 08:00 in Atlantis", new Closure("x", 1)));
        assertThrows(IllegalArgumentException.class, () -> probe.repeat("x", "daily 08:00 except holidays", new Closure("x", 1)));
        assertThrows(IllegalArgumentException.class, () -> probe.repeat("x", "daily " + "08:00,".repeat(200) + "09:00", new Closure("x", 1)));
        List<String> ran = record();
        jobs.advance(Duration.ofDays(3));
        assertEquals(3, ran.stream().filter("ann1@08:00"::equals).count(), ran.toString());
        assertEquals(3, ran.stream().filter(s -> s.equals("bob1@13:00") || s.equals("bob1@12:00")).count(), ran.toString());
        assertEquals(7, ran.size(), ran.toString());

        // a restart: what was scheduled at run time is still there
        containers.removeLast().close();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        JobEntry entry = jobs.list("close").stream().filter(e -> e.key().equals("bob")).findFirst().orElseThrow();
        assertEquals("daily 08:00 in America/New_York", entry.schedule());
        assertEquals(JobState.WAITING, entry.state());
        assertTrue(entry.next().isAfter(jobs.now()));
        assertTrue(probe.cancel("bob"));
        assertEquals(List.of("ann"), jobs.list("close").stream().map(JobEntry::key).toList());
        ran.clear();
        jobs.advance(Duration.ofDays(6));   // this clock began at today again
        assertTrue(ran.size() >= 1 && ran.stream().allMatch(s -> s.startsWith("ann")), ran.toString());
    }

    @Test void sayingTheSameScheduleAgainChangesOnlyTheData() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        List<String> ran = record();
        probe.repeat("a", "every 1h", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        minutes(jobs, 30);
        Instant next = jobs.list("close").getFirst().next();
        probe.repeat("a", "Every  60m", new Closure("a", 2));
        assertEquals(next, jobs.list("close").getFirst().next(), "an application may say it at every start");
        jobs.advance(Duration.ZERO);
        assertEquals(1, ran.size());
        minutes(jobs, 30);
        assertTrue(ran.getLast().startsWith("a2"), ran.toString());
        probe.repeat("a", "every 2h", new Closure("a", 3));
        jobs.advance(Duration.ZERO);
        assertEquals(3, ran.size(), "another schedule begins anew");
        probe.in("a", Duration.ofMinutes(5), new Closure("a", 4));
        jobs.advance(Duration.ofDays(1));
        assertEquals(4, ran.size(), "at and in replace the repetition: " + ran);
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void aRepeatingKeyRetriesThenGoesOnAndCanBeStoppedWhileItRuns() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE.retry(1, "1m")));
        Instant begin = jobs.now();
        List<Long> ran = new ArrayList<>();
        AtomicInteger fail = new AtomicInteger(4);
        probe.work = c -> {
            ran.add(Duration.between(begin, jobs.now()).toMinutes());
            if (ran.size() == 6) assertTrue(probe.cancel("a"));
            else if (fail.getAndDecrement() > 0) throw new IllegalStateException("no");
        };
        probe.repeat("a", "every 10m", new Closure("a", 1));
        minutes(jobs, 5);
        assertEquals(Optional.of(JobState.WAITING), probe.state("a"), "out of retries, it waits for its next time");
        assertEquals("IllegalStateException: no", jobs.list("close").getFirst().lastError());
        minutes(jobs, 95);
        assertEquals(List.of(0L, 1L, 10L, 11L, 20L, 30L), ran);
        assertEquals(Optional.empty(), probe.state("a"));
    }

    @Test void changesDuringItsRunCount() {
        jobs = manual(store(), r -> probe(r, JobOptions.NONE));
        List<Integer> data = new ArrayList<>();
        probe.work = c -> {
            data.add(c.attempt());
            if (c.attempt() < 3) probe.repeat("a", "every 10m", new Closure("a", c.attempt() + 1));
        };
        probe.repeat("a", "every 10m", new Closure("a", 1));
        jobs.advance(Duration.ZERO);
        assertEquals(List.of(1), data, "the same schedule: not once more at once");
        minutes(jobs, 30);
        assertEquals(List.of(1, 2, 3, 3), data);
    }

    @Test void aKeyThatSkipsMissedTimesDoesNotRunThemAtStart() {
        for (boolean skip : new boolean[] {false, true}) {
            JobStore store = store();
            JobOptions options = skip ? JobOptions.NONE.skipMissed() : JobOptions.NONE;
            jobs = manual(store, r -> probe(r, options));
            probe.repeat("a", "daily 08:00", new Closure("a", 1));
            probe.in("once", Duration.ofHours(1), new Closure("once", 1));
            containers.removeLast().close();
            List<String> ran = record();
            Shaky later = new Shaky(store);
            later.shift = Duration.ofDays(3);
            jobs = manual(later, r -> probe(r, options));
            jobs.advance(Duration.ZERO);
            assertEquals(skip ? 1 : 2, ran.size(), "what runs once is never skipped: " + ran);
            jobs.advance(Duration.ofDays(1));
            assertEquals(skip ? 2 : 3, ran.size(), ran.toString());
        }
    }

    // ------------------------------------------------------------------ days off, priorities, listeners

    @Test void daysOffAreLeftOutEvenIfTheyAreAddedLater() {
        Set<LocalDate> off = ConcurrentHashMap.newKeySet();
        List<Instant> ran = new ArrayList<>();
        jobs = manual(store(), r -> {
            r.daysOff("holidays", off::contains);
            r.repeat("shop", "daily 09:00 except holidays", JobOptions.NONE, () -> ran.add(jobs.now()));
            probe(r, JobOptions.NONE);
        });
        LocalDate first = LocalDate.ofInstant(jobs.list().getFirst().next(), ZoneOffset.UTC);
        off.add(first);   // its time is set already
        off.add(first.plusDays(2));
        off.add(first.plusDays(3));
        for (int i = 0; i < 60; i++) probe.repeat(i, "daily 09:00 except holidays", new Closure("" + i, 1));
        jobs.advance(Duration.ofDays(5));
        assertEquals(List.of(first.plusDays(1), first.plusDays(4)), ran.stream().map(t -> LocalDate.ofInstant(t, ZoneOffset.UTC)).toList());
        assertEquals(120, probe.seen.size());
    }

    @Test void daysOffThatCannotBeToldDoNotStopTheJob() {
        AtomicInteger mood = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();
        JobStore store = store();
        jobs = manual(store, r -> {
            r.daysOff("odd", day -> {
                if (mood.get() == 1) throw new IllegalStateException("the calendar is away");
                return mood.get() == 2;   // every day
            });
            r.repeat("shop", "daily 09:00 except odd", JobOptions.NONE, runs::incrementAndGet);
            probe(r, JobOptions.NONE);
        });
        probe.repeat("a", "daily 09:00 except odd", new Closure("a", 1));
        mood.set(1);
        jobs.advance(Duration.ofDays(3));
        assertEquals(3, runs.get());
        assertEquals(3, probe.seen.size());
        mood.set(2);
        jobs.advance(Duration.ofDays(3));
        assertEquals(3, runs.get(), "every day is off");
        assertThrows(IllegalStateException.class, () -> probe.repeat("b", "daily 09:00 except odd", new Closure("b", 1)));

        // an older version of the application, which knows neither these days off nor what this row says
        containers.removeLast().close();
        Draft draft = new Draft("close", "strange");
        draft.schedule = "fortnightly 09:00";
        draft.data = "{\"pem\":\"s\",\"attempt\":1}";
        draft.due = jobs.now().minusSeconds(5);
        assertTrue(store.insert(draft.row()));
        probe.seen.clear();
        jobs = manual(store, r -> probe(r, JobOptions.NONE));
        jobs.advance(Duration.ofDays(30));
        assertEquals(1, probe.seen.stream().filter(c -> c.pem().equals("s")).count());
        assertEquals(Optional.of(JobState.FAILED), probe.state("strange"), "it says so instead of vanishing");
        assertTrue(probe.seen.stream().anyMatch(c -> c.pem().equals("a")));
    }

    @Test void theMoreImportantGoesFirst() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        Map<String, Probe> probes = new LinkedHashMap<>();
        CountDownLatch queued = new CountDownLatch(1);      // or a busy machine is through with the unimportant before there is anything else
        for (String name : new String[] {"low", "normal", "high"}) {
            Probe p = new Probe();
            p.work = c -> {
                order.add(name);
                if (!name.equals("low")) return;
                try {
                    queued.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            };
            probes.put(name, p);
        }
        Jobs live = start(store(), r -> {
            r.oneShot("low", Closure.class, JobOptions.NONE.priority(Priority.LOW).lock("one"), probes.get("low"));
            r.oneShot("normal", Closure.class, JobOptions.NONE.lock("one"), probes.get("normal"));
            r.oneShot("high", Closure.class, JobOptions.NONE.priority(Priority.HIGH), probes.get("high"));
        }, "--scheduler.max-running=1");
        probes.keySet().forEach(live::pause);
        for (int i = 0; i < 80; i++) probes.get("low").now(i, new Closure("", 1));   // more than one look reads
        for (int i = 0; i < 3; i++) probes.get("normal").now(i, new Closure("", 1));
        for (int i = 0; i < 3; i++) probes.get("high").now(i, new Closure("", 1));
        Thread.sleep(500);                                  // a look that began before the last of them came would not see that one
        live.resume("high");
        live.resume("normal");
        await(() -> order.size() == 6);
        assertEquals(List.of("high", "high", "high", "normal", "normal", "normal"), order);
        live.resume("low");
        await(() -> order.size() > 6);
        live.pause("normal");
        live.pause("high");
        probes.get("normal").now("n", new Closure("", 1));
        probes.get("high").now("h", new Closure("", 1));
        live.resume("high");
        live.resume("normal");
        queued.countDown();
        await(() -> order.contains("high") && order.lastIndexOf("normal") > 6);
        int high = order.lastIndexOf("high");
        int normal = order.lastIndexOf("normal");
        await(() -> order.size() == 88);
        assertTrue(high > 6 && high < 87 && normal < 87, "they overtook the queue of the unimportant: " + high + ", " + normal);
    }

    @Test void successesAreToldOnceTheyAreWritten() {
        List<String> told = new CopyOnWriteArrayList<>();
        AtomicInteger fail = new AtomicInteger(1);
        Jobs[] self = new Jobs[1];
        try (Jobs own = Jobs.builder().store(store()).set("scheduler.manual", "true").onFailure(e -> told.add("failed " + e.attempt()))
                .onSuccess(e -> {
                    assertFalse(e.took().isNegative());
                    told.add(e.name() + e.key() + " " + e.attempt() + " " + probe.state("a") + " " + self[0].store().read("#lock", "door").orElseThrow().owner());
                    throw new IllegalStateException("the listener's own trouble");
                })
                .oneShot("close", Closure.class, JobOptions.NONE.lock("door").retry(2, "1s"), probe)
                .repeat("tick", "every 1h", JobOptions.NONE.overlap(), () -> { }).start()) {
            self[0] = own;
            own.pause("tick");
            probe.work = c -> { if (fail.getAndDecrement() > 0) throw new IllegalStateException("no"); };
            probe.now("a", new Closure("a", 1));
            own.advance(Duration.ofMinutes(1));
            assertEquals(List.of("failed 1", "closea 2 Optional.empty null"), told, "the row is gone and the lock is free");
        }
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
