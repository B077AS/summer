package io.github.b077as.summer.scheduler;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.core.Task;

import java.lang.System.Logger.Level;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * The application's jobs: take it to pause, resume, run or list them. One-off jobs are scheduled through their own
 * {@link OneShot} class.
 * <p>
 * Every change to a job is a conditional write on its row, tried again if another instance wrote first. That is all the
 * coordination there is: one instance of many wins a claim, and a run that was taken over can no longer write.
 */
@Component
public class Jobs {
    private static final System.Logger LOG = System.getLogger(Jobs.class.getName());
    private static final String LOCK = "#lock";
    /** A time passed by less than this is not "missed": it is the ordinary delay of polling. */
    private static final Duration LATE = Duration.ofMinutes(1);
    /** How often a run may vanish with its instance, on top of the retries, before the job is left alone. */
    private static final int DEATHS = 5;

    private record Definition(String name, Schedule schedule, Task action, OneShot<?> job, Class<?> type, JobOptions options) { }

    /** A claimed run. */
    private static final class Claim {
        final Definition definition;
        final String key;
        final String owner;
        final long revision;
        final boolean scheduled;
        final String data;
        volatile Thread thread;
        volatile boolean lost;
        volatile boolean done;
        boolean timedOut;
        boolean abandoned;

        Claim(Definition definition, String key, String owner, long revision, boolean scheduled, String data) {
            this.definition = definition;
            this.key = key;
            this.owner = owner;
            this.revision = revision;
            this.scheduled = scheduled;
            this.data = data;
        }
    }

    private final JobStore store;
    private final Settings settings;
    private final Events events;
    private final Json77 json;
    private final ZoneId zone;
    private final Duration poll;
    private final Duration lease;
    private final Duration shutdownWait;
    private final int maxRunning;
    private final boolean manual;
    private final String instance = UUID.randomUUID().toString();
    private final AtomicLong runs = new AtomicLong();

    private final Map<String, Definition> definitions = new LinkedHashMap<>();
    private final Map<String, Claim> running = new ConcurrentHashMap<>();
    private final Semaphore wake = new Semaphore(0);
    private volatile Instant virtualNow;
    private volatile boolean started;
    private volatile boolean stopping;
    private Thread dispatcher;
    private ScheduledExecutorService timer;

    public Jobs(JobStore store, Settings settings, Events events, Optional<Json77> json) {
        this.store = store;
        this.settings = settings;
        this.events = events;
        this.json = json.orElseGet(() -> Json77.builder().build());
        this.zone = settings.get("scheduler.zone").map(ZoneId::of).orElseGet(ZoneId::systemDefault);
        this.poll = duration("scheduler.poll", "5s");
        this.lease = duration("scheduler.lease", "1m");
        this.shutdownWait = duration("scheduler.shutdown-wait", "30s");
        this.maxRunning = Integer.parseInt(settings.get("scheduler.max-running", "100").strip());
        this.manual = Boolean.parseBoolean(settings.get("scheduler.manual", "false").strip());
        if (manual) virtualNow = store.now();
    }

    private Duration duration(String key, String otherwise) {
        return Schedule.Words.duration(settings.get(key, otherwise));
    }

    // ------------------------------------------------------------------ control

    /** Stops a job from running until {@link #resume}, on every instance, and through restarts if the store keeps them. */
    public void pause(String name) { setPaused(known(name), true); }

    public void resume(String name) {
        setPaused(known(name), false);
        wake.release();
    }

    /** One extra run of a repeating job, as soon as it is free, whether or not it is paused. Asking twice is asking once. */
    public void runNow(String name) {
        Definition definition = known(name);
        if (definition.schedule() == null) throw new IllegalArgumentException(name + " is a one-off job: use its now(key, data)");
        control(definition, draft -> draft.requested = true);
        wake.release();
    }

    public List<JobInfo> list() {
        Instant now = now();
        List<JobInfo> out = new ArrayList<>();
        for (Definition definition : definitions.values()) {
            int live = 0;
            int waiting = 0;
            int failed = 0;
            boolean paused = false;
            Instant next = null;
            Instant lastStart = null;
            Instant lastEnd = null;
            String lastError = null;
            for (JobRow row : store.rows(definition.name())) {
                if (row.key().isEmpty()) paused = row.paused();
                if (!row.free(now)) live++;
                else if (row.due() != null) waiting++;
                else if (row.lastError() != null && !row.key().isEmpty()) failed++;
                if (row.due() != null && (next == null || row.due().isBefore(next))) next = row.due();
                if (row.lastStart() != null && (lastStart == null || row.lastStart().isAfter(lastStart))) lastStart = row.lastStart();
                if (row.lastEnd() != null && (lastEnd == null || row.lastEnd().isAfter(lastEnd))) {
                    lastEnd = row.lastEnd();
                    lastError = row.lastError();
                }
            }
            String schedule = definition.schedule() == null ? null : definition.schedule().toString();
            out.add(new JobInfo(definition.name(), schedule, paused, live, waiting, failed, next, lastStart, lastEnd, lastError));
        }
        return out;
    }

    /**
     * For tests, with {@code scheduler.manual=true}: moves the scheduler's clock forward, running on the way everything that
     * becomes due, one job at a time. {@code advance(Duration.ZERO)} runs what is due already.
     */
    public void advance(Duration by) {
        if (!manual) throw new IllegalStateException("advance needs scheduler.manual=true");
        Instant target = virtualNow.plus(by);
        for (int step = 0; step < 1_000_000; step++) {
            List<Claim> claims = claim(virtualNow, 1);
            if (!claims.isEmpty()) {
                Thread thread = launch(claims.getFirst());
                join(thread, null);
                continue;
            }
            Optional<Instant> next = store.nextDue(active(), virtualNow);
            if (next.isEmpty() || next.get().isAfter(target)) {
                virtualNow = target;
                return;
            }
            virtualNow = next.get();
        }
        throw new IllegalStateException("advance(" + by + ") did not finish after a million steps");
    }

    // ------------------------------------------------------------------ definitions

    void repeat(String name, String schedule, JobOptions options, Task action) {
        String written = settings.get("scheduler.jobs." + name + ".schedule", schedule);
        Schedule parsed;
        try {
            parsed = Schedule.parse(written);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("scheduler.jobs." + name + ".schedule: " + e.getMessage(), e);
        }
        if (enabled(name)) define(new Definition(name, parsed, action, null, null, options));
    }

    <D> void oneShot(String name, Class<D> type, JobOptions options, OneShot<D> job) {
        job.bind(this, name);   // even when disabled here: the run is stored, for an instance that does run it
        if (enabled(name)) define(new Definition(name, null, null, job, type, options));
    }

    private boolean enabled(String name) { return Boolean.parseBoolean(settings.get("scheduler.jobs." + name + ".enabled", "true").strip()); }

    private void define(Definition definition) {
        if (definitions.put(definition.name(), definition) != null) throw new IllegalStateException("two jobs are named " + definition.name());
    }

    private Definition known(String name) {
        Definition definition = definitions.get(name);
        if (definition == null) throw new IllegalArgumentException("no job is named " + name + "; there are " + definitions.keySet());
        return definition;
    }

    /** Brings the stored state of a job in line with what the code now says, keeping what was paused or waiting. */
    private void register(Definition definition) {
        JobOptions options = definition.options();
        if (options.formerName() != null) store.rename(options.formerName(), definition.name());
        control(definition, draft -> {
            Schedule schedule = definition.schedule();
            if (schedule == null) return;
            Instant now = now();
            if (!schedule.toString().equals(draft.schedule) || draft.due == null) {
                draft.schedule = schedule.toString();
                draft.due = schedule.first(now, zone);
                draft.attempts = 0;
            } else if (options.skipping() && draft.due.isBefore(now.minus(LATE))) {
                draft.due = schedule.next(draft.due, now, zone);
            }
            if (options.startup()) draft.requested = true;
        });
    }

    /** Changes the row with the empty key, creating it first if need be. */
    private void control(Definition definition, Consumer<Draft> change) {
        while (true) {
            Optional<JobRow> row = store.read(definition.name(), "");
            Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(definition.name(), ""));
            change.accept(draft);
            if (row.isPresent() ? store.replace(draft.row()) : store.insert(draft.row())) return;
        }
    }

    private void setPaused(Definition definition, boolean paused) { control(definition, draft -> draft.paused = paused); }

    // ------------------------------------------------------------------ one-off jobs

    JobStore store() { return store; }

    /** {@code into} is the store, or the store writing through a caller's transaction: the same rows, committed with it. */
    void schedule(JobStore into, String name, Object key, Instant when, Object data) {
        String id = key(key);
        String stored = write(data);
        Objects.requireNonNull(when, "when");
        for (int tries = 0; ; tries++) {
            Optional<JobRow> row = into.read(name, id);
            Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(name, id));
            draft.due = when;
            draft.data = stored;
            draft.revision++;
            draft.attempts = 0;
            draft.lastError = null;
            if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) break;
            contended(name, tries);
        }
        wake.release();
    }

    /** A write that keeps losing is in a transaction that cannot see the winner's row: say so instead of spinning. */
    private static void contended(String name, int tries) {
        if (tries > 100) throw new IllegalStateException("cannot schedule " + name + ": the row keeps changing, or this transaction "
                + "cannot see the change (use READ COMMITTED)");
    }

    boolean scheduleNow(JobStore into, String name, Object key, Object data) {
        String id = key(key);
        String stored = write(data);
        for (int tries = 0; ; tries++) {
            Instant now = now();
            Optional<JobRow> row = into.read(name, id);
            // a run under way keeps its due time, so this covers it, unless it was cancelled: then a new one may queue behind
            if (row.isPresent() && row.get().due() != null) return false;
            Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(name, id));
            draft.due = now;
            draft.data = stored;
            draft.revision++;
            draft.attempts = 0;
            draft.lastError = null;
            if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) break;
            contended(name, tries);
        }
        wake.release();
        return true;
    }

    boolean cancel(JobStore into, String name, Object key) {
        String id = key(key);
        for (int tries = 0; ; tries++) {
            Optional<JobRow> row = into.read(name, id);
            if (row.isEmpty()) return false;
            if (row.get().free(now())) {
                if (into.delete(row.get())) return true;
            } else {
                // running: keep the row, so that the key stays taken until the run ends
                Draft draft = new Draft(row.get());
                draft.due = null;
                draft.revision++;
                if (into.replace(draft.row())) return true;
            }
            contended(name, tries);
        }
    }

    Optional<JobState> state(String name, Object key) {
        Instant now = now();
        return store.read(name, key(key)).map(row -> !row.free(now) ? JobState.RUNNING : row.due() != null ? JobState.WAITING : JobState.FAILED);
    }

    private static String key(Object key) {
        String text = Objects.requireNonNull(key, "key").toString();
        if (text.isBlank() || text.length() > 200) throw new IllegalArgumentException("a job key is 1 to 200 characters");
        return text;
    }

    private String write(Object data) {
        return json.write(Objects.requireNonNull(data, "data"));
    }

    // ------------------------------------------------------------------ running

    Instant now() { return manual ? virtualNow : store.now(); }

    synchronized void start() {
        if (started) return;
        for (Definition definition : definitions.values()) register(definition);
        started = true;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("summer-jobs-timer").factory());
        if (manual) return;
        long beat = Math.max(1, lease.toMillis() / 3);
        timer.scheduleWithFixedDelay(this::renew, beat, beat, TimeUnit.MILLISECONDS);
        dispatcher = Thread.ofVirtual().name("summer-jobs").start(this::dispatch);
    }

    private void dispatch() {
        while (!stopping) {
            Duration wait = poll;
            try {
                Instant now = now();
                for (Claim claim : claim(now, maxRunning - running.size())) launch(claim);
                Optional<Instant> next = store.nextDue(active(), now);
                if (next.isPresent() && Duration.between(now, next.get()).compareTo(wait) < 0) wait = Duration.between(now, next.get());
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "cannot reach the job store; trying again in " + poll, e);
            }
            try {
                wake.tryAcquire(Math.max(1, wait.toMillis()), TimeUnit.MILLISECONDS);
                wake.drainPermits();
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** The names this instance runs and that are not paused. */
    private List<String> active() {
        List<String> names = new ArrayList<>(definitions.keySet());
        for (JobRow control : store.controls(definitions.keySet())) if (control.paused()) names.remove(control.name());
        return names;
    }

    private List<Claim> claim(Instant now, int free) {
        List<Claim> claims = new ArrayList<>();
        if (free <= 0) return claims;
        Map<String, JobRow> candidates = new LinkedHashMap<>();
        List<String> active = new ArrayList<>(definitions.keySet());
        for (JobRow control : store.controls(definitions.keySet())) {
            if (control.paused()) active.remove(control.name());
            if (control.requested() && control.free(now)) candidates.put(control.name() + "\n", control);
        }
        // a backlog waiting for a lock that is held would otherwise fill the batch, and nothing else would get a turn
        for (Definition definition : definitions.values()) {
            String lock = definition.options().lockName();
            if (lock != null && store.read(LOCK, lock).map(row -> !row.free(now)).orElse(false)) active.remove(definition.name());
        }
        // more than asked for, since some may be waiting for a lock or be taken by another instance first
        for (JobRow row : store.due(active, now, free + 50)) candidates.putIfAbsent(row.name() + "\n" + row.key(), row);
        for (Map.Entry<String, JobRow> candidate : candidates.entrySet()) {
            if (claims.size() == free || stopping) break;
            Claim running = this.running.get(candidate.getKey());
            if (running != null && !running.definition.options().overlapping()) continue;   // ours, even if its lease ran out
            try {
                claim(candidate.getValue(), now).ifPresent(claims::add);
            } catch (RuntimeException e) {
                if (claims.isEmpty()) throw e;
                break;   // what is claimed already must still be started
            }
        }
        return claims;
    }

    private Optional<Claim> claim(JobRow row, Instant now) {
        Definition definition = definitions.get(row.name());
        boolean overlapping = definition.options().overlapping();
        String lock = definition.options().lockName();
        String owner = instance + "/" + runs.incrementAndGet();
        boolean scheduled = row.due() != null && !row.due().isAfter(now);
        if (lock != null && !lock(lock, owner, now)) return Optional.empty();
        Draft draft = new Draft(row);
        draft.requested = false;
        draft.lastStart = now;
        if (overlapping) {
            // nothing holds the row: the next time is set now, and the run is on its own
            if (scheduled) draft.due = definition.schedule().next(row.due(), now, zone);
        } else {
            if (row.owner() != null) {
                // the run that held it never ended: its instance died, perhaps because of this very job
                draft.attempts = row.attempts() + 1;
                if (draft.attempts > DEATHS + definition.options().retries()) {
                    giveUp(definition, row, draft, now);
                    if (lock != null) unlock(lock, owner);
                    return Optional.empty();
                }
            }
            draft.owner = owner;
            draft.leaseUntil = now.plus(lease);
        }
        if (!store.replace(draft.row())) {
            if (lock != null) unlock(lock, owner);
            return Optional.empty();
        }
        return Optional.of(new Claim(definition, row.key(), owner, row.revision(), scheduled, row.data()));
    }

    private void giveUp(Definition definition, JobRow row, Draft draft, Instant now) {
        draft.owner = null;
        draft.leaseUntil = null;
        draft.lastEnd = now;
        draft.lastError = "given up: " + (draft.attempts - 1) + " runs in a row never ended";
        if (definition.job() != null) {
            draft.due = null;
        } else {
            draft.due = definition.schedule().next(row.due() == null ? now : row.due(), now, zone);
            draft.attempts = 0;
        }
        if (store.replace(draft.row())) {
            LOG.log(Level.ERROR, "{0} {1}: {2}", definition.name(), row.key(), draft.lastError);
        }
    }

    private boolean lock(String name, String owner, Instant now) {
        Optional<JobRow> row = store.read(LOCK, name);
        if (row.isPresent() && !row.get().free(now)) return false;
        Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(LOCK, name));
        draft.owner = owner;
        draft.leaseUntil = now.plus(lease);
        return row.isPresent() ? store.replace(draft.row()) : store.insert(draft.row());
    }

    private void unlock(String name, String owner) {
        while (true) {
            Optional<JobRow> row = store.read(LOCK, name);
            if (row.isEmpty() || !owner.equals(row.get().owner())) return;
            Draft draft = new Draft(row.get());
            draft.owner = null;
            draft.leaseUntil = null;
            if (store.replace(draft.row())) return;
        }
    }

    private String runningId(Claim claim) {
        String id = claim.definition.name() + "\n" + claim.key;
        return claim.definition.options().overlapping() ? id + "\n" + claim.owner : id;
    }

    private Thread launch(Claim claim) {
        Thread thread = Thread.ofVirtual().name("job-" + claim.definition.name()).unstarted(() -> execute(claim));
        claim.thread = thread;
        running.put(runningId(claim), claim);
        thread.start();
        return thread;
    }

    private void execute(Claim claim) {
        Duration limit = claim.definition.options().limit();
        ScheduledFuture<?> alarm = limit == null ? null : timer.schedule(() -> {
            synchronized (claim) {
                if (claim.done) return;
                claim.timedOut = true;
                claim.thread.interrupt();
            }
        }, limit.toNanos(), TimeUnit.NANOSECONDS);
        Throwable failure = null;
        try {
            ScopedValue.where(Run.CURRENT, () -> !claim.lost && holds(claim)).call(() -> {
                RequestScope.run(() -> invoke(claim));
                return null;
            });
        } catch (Throwable e) {   // an Error too: the job's state must not stay "running"
            failure = e;
        }
        synchronized (claim) {
            claim.done = true;   // from here on the alarm may not interrupt the writes
            Thread.interrupted();
        }
        if (alarm != null) alarm.cancel(false);
        if (claim.timedOut) failure = new IllegalStateException("timed out after " + limit, failure);
        try {
            finish(claim, failure);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "cannot record the end of " + claim.definition.name() + "; it runs again when its lease ends", e);
        } finally {
            running.remove(runningId(claim));
            wake.release();
        }
    }

    private void invoke(Claim claim) throws Exception {
        Definition definition = claim.definition;
        if (definition.job() == null) definition.action().run();
        else run(definition.job(), definition.type(), claim.data);
    }

    @SuppressWarnings("unchecked")
    private <D> void run(OneShot<D> job, Class<?> type, String data) throws Exception {
        job.run((D) json.bind(json.parse(data), type));
    }

    private boolean holds(Claim claim) {
        if (claim.definition.options().overlapping()) return true;
        return store.read(claim.definition.name(), claim.key).map(row -> claim.owner.equals(row.owner())).orElse(false);
    }

    private void finish(Claim claim, Throwable failure) {
        Definition definition = claim.definition;
        JobOptions options = definition.options();
        String lock = options.lockName();
        try {
            while (true) {
                Optional<JobRow> stored = store.read(definition.name(), claim.key);
                if (stored.isEmpty()) return;
                JobRow row = stored.get();
                Draft draft = new Draft(row);
                Instant now = now();
                if (!options.overlapping()) {
                    if (!claim.owner.equals(row.owner())) {
                        LOG.log(Level.WARNING, "{0} was taken over while it ran here: nothing is recorded", definition.name());
                        return;
                    }
                    draft.owner = null;
                    draft.leaseUntil = null;
                }
                draft.lastEnd = now;
                boolean retry = false;
                if (claim.abandoned && failure != null) {
                    // shutting down cut it short: leave it as it was, to run again
                    if (!claim.scheduled) draft.requested = true;
                } else if (row.revision() != claim.revision) {
                    // rescheduled or cancelled while it ran: the new time stands
                    if (definition.job() != null && row.due() == null) {
                        if (store.delete(row)) return;
                        continue;
                    }
                } else if (failure == null) {
                    draft.attempts = 0;
                    draft.lastError = null;
                    if (definition.job() != null) {
                        if (store.delete(row)) return;
                        continue;
                    }
                    if (!options.overlapping() && claim.scheduled) draft.due = definition.schedule().next(row.due(), now, zone);
                } else {
                    draft.attempts = row.attempts() + 1;
                    draft.lastError = message(failure);
                    Instant again = draft.attempts > options.retries() ? null
                            : now.plus(options.retryAfter().multipliedBy(1L << Math.min(draft.attempts - 1, 20)));
                    retry = again != null;
                    if (definition.job() != null) {
                        draft.due = again;
                    } else if (!options.overlapping()) {
                        Instant next = claim.scheduled ? definition.schedule().next(row.due(), now, zone) : row.due();
                        retry = again != null && again.isBefore(next);
                        draft.due = retry ? again : next;
                        if (!retry) draft.attempts = 0;
                    }
                }
                if (store.replace(draft.row())) {
                    if (failure != null && !claim.abandoned) failed(claim, row.attempts() + 1, failure, retry);
                    return;
                }
                if (options.overlapping()) return;   // only the record of the last run: another run wrote first
            }
        } finally {
            if (lock != null) unlock(lock, claim.owner);
        }
    }

    private void failed(Claim claim, int attempt, Throwable failure, boolean retry) {
        String what = claim.definition.name() + (claim.key.isEmpty() ? "" : " [" + claim.key + "]");
        LOG.log(retry ? Level.WARNING : Level.ERROR, "job " + what + " failed, attempt " + attempt + (retry ? ", will retry" : ""), failure);
        events.publish(new JobFailed(claim.definition.name(), claim.key, attempt, failure, retry));
    }

    private static String message(Throwable failure) {
        String text = failure.getClass().getSimpleName() + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
        return text.length() > 1000 ? text.substring(0, 1000) : text;
    }

    /** Extends the leases of the runs under way. */
    private void renew() {
        for (Claim claim : running.values()) {
            if (claim.definition.options().overlapping()) continue;
            try {
                // a run that has just ended gave the row up itself
                if (!extend(claim.definition.name(), claim.key, claim.owner) && !claim.done) {
                    claim.lost = true;
                    LOG.log(Level.WARNING, "the lease of {0} was lost: another instance may run it", claim.definition.name());
                }
                String lock = claim.definition.options().lockName();
                if (lock != null) extend(LOCK, lock, claim.owner);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "cannot renew the lease of " + claim.definition.name(), e);
            }
        }
    }

    private boolean extend(String name, String key, String owner) {
        while (true) {
            Optional<JobRow> row = store.read(name, key);
            if (row.isEmpty() || !owner.equals(row.get().owner())) return false;
            Draft draft = new Draft(row.get());
            draft.leaseUntil = now().plus(lease);
            if (store.replace(draft.row())) return true;
        }
    }

    /** No new runs; those under way get {@code scheduler.shutdown-wait}, then are interrupted and left to run again. */
    synchronized void stop() {
        if (!started || stopping) return;
        stopping = true;
        wake.release();
        if (dispatcher != null) join(dispatcher, Duration.ofSeconds(5));
        Instant deadline = Instant.now().plus(shutdownWait);
        for (Claim claim : running.values()) join(claim.thread, Duration.between(Instant.now(), deadline));
        for (Claim claim : running.values()) {
            synchronized (claim) {
                claim.abandoned = true;
                if (!claim.done) claim.thread.interrupt();
            }
        }
        for (Claim claim : running.values()) join(claim.thread, Duration.ofSeconds(5));
        timer.shutdownNow();
    }

    private static void join(Thread thread, Duration atMost) {
        try {
            if (atMost == null) thread.join();
            else if (atMost.isPositive()) thread.join(atMost);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
