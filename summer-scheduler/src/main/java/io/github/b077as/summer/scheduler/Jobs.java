package io.github.b077as.summer.scheduler;

import io.github.b077as.json.Json77;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.core.CurrentTransaction;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Measured;
import io.github.b077as.summer.core.Metrics;
import io.github.b077as.summer.core.RequestScope;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.core.Task;

import javax.sql.DataSource;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The application's jobs: take it to pause, resume, run or list them. One-off jobs are scheduled through their own
 * {@link OneShot} class.
 * <p>
 * Every change to a job is a conditional write on its row, tried again if another instance wrote first. That is all the
 * coordination there is: one instance of many wins a claim, and a run that was taken over can no longer write.
 */
@Component
public class Jobs implements Measured, AutoCloseable {
    private static final System.Logger LOG = System.getLogger(Jobs.class.getName());
    private static final String LOCK = "#lock";
    /** A time passed by less than this is not "missed": it is the ordinary delay of polling. */
    private static final Duration LATE = Duration.ofMinutes(1);
    /** How often a run may vanish with its instance, on top of the retries, before the job is left alone. */
    private static final int DEATHS = 5;
    /** Rows read beyond what is asked for, since some may wait for a lock or go to another instance. */
    private static final int SPARE = 50;
    /** Whatever {@code scheduler.max-running} allows: what is left over is read in the next look. */
    private static final int MOST_AT_ONCE = 1000;
    private static final String UNREADABLE = "its schedule cannot be read";
    private static final int LONGEST_SCHEDULE = 500;
    private static final int REMEMBERED = 10_000;
    private static final Duration MISSED = Duration.ofMillis(50);
    /** Later than anybody means, and far from where milliseconds overflow. */
    private static final Instant LATEST = Instant.parse("9999-12-31T00:00:00Z");
    private static final Duration LONGEST_LIMIT = Duration.ofDays(36_500);

    private record Definition(String name, Schedule schedule, Task action, OneShot<?> job, Class<?> type, JobOptions options) { }

    /** A claimed run. */
    private static final class Claim {
        final Definition definition;
        final String key;
        final String owner;
        final long revision;
        final boolean scheduled;
        final String data;
        /** The row as this claim wrote it; the end of a short run finds it unchanged and need not read it again. */
        final JobRow row;
        /** By the clock that nobody sets ({@link System#nanoTime}): until then the lease holds, whatever the store says or fails to say. */
        volatile long heldUntil;
        volatile Thread thread;
        volatile boolean lost;
        volatile boolean done;
        volatile boolean abandoned;
        boolean timedOut;

        Claim(Definition definition, String owner, boolean scheduled, JobRow row, long heldUntil) {
            this.definition = definition;
            this.key = row.key();
            this.owner = owner;
            this.revision = row.revision();
            this.scheduled = scheduled;
            this.data = row.data();
            this.row = row;
            this.heldUntil = heldUntil;
        }

        String lock() { return definition.options().lockName(); }
    }

    private final JobStore store;
    private final Function<String, Optional<String>> settings;
    private final Consumer<Object> events;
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
    private final Map<String, DaysOff> daysOff = new ConcurrentHashMap<>();
    /** The schedules that rows bring with them, read once. */
    private final Map<String, Schedule> parsed = new ConcurrentHashMap<>();
    private volatile Instant since;
    private final Map<String, Claim> running = new ConcurrentHashMap<>();
    private final Semaphore wake = new Semaphore(0);
    private final ReentrantLock claiming = new ReentrantLock();
    /** Under {@link #claiming}: rows that somebody else holds filled the last look, so the next one leaves them out. */
    private boolean crowded;
    private volatile Instant virtualNow;
    private volatile boolean started;
    private volatile boolean stopping;
    private volatile boolean closed;
    /** The dispatcher took as many jobs as there was room for: a run that ends makes room, and wakes it. */
    private volatile boolean full;
    private Thread dispatcher;
    private volatile Metrics metrics;     // null if nobody looks
    ScheduledThreadPoolExecutor timer;   // seen by a test

    public Jobs(JobStore store, Settings settings, Events events, Optional<Json77> json) {
        this(store, settings::get, events::publish, json);
    }

    private Jobs(JobStore store, Function<String, Optional<String>> settings, Consumer<Object> events, Optional<Json77> json) {
        this.store = store;
        this.settings = settings;
        this.events = events;
        this.json = json.orElseGet(() -> Json77.builder().build());
        this.zone = setting("scheduler.zone", null, text -> text == null ? ZoneId.systemDefault() : ZoneId.of(text.strip()));
        this.poll = positive("scheduler.poll", "5s");
        this.lease = positive("scheduler.lease", "1m");
        this.shutdownWait = duration("scheduler.shutdown-wait", "30s");
        this.maxRunning = setting("scheduler.max-running", "100", text -> {
            int max = Integer.parseInt(text.strip());
            if (max < 1) throw new IllegalArgumentException("at least 1");
            return max;
        });
        this.manual = setting("scheduler.manual", "false", Converters.BOOLEAN.parse());
        if (manual) virtualNow = store.now();
    }

    /** A setting that makes no sense stops the start, and says which: a scheduler that quietly runs nothing is worse. */
    private <T> T setting(String key, String otherwise, Function<String, T> parse) {
        String text = settings.apply(key).orElse(otherwise);
        try {
            return parse.apply(text);
        } catch (RuntimeException e) {
            throw new IllegalStateException(key + "=" + text + " cannot be used" + (e.getMessage() == null ? "" : ": " + e.getMessage()), e);
        }
    }

    private Duration duration(String key, String otherwise) {
        return setting(key, otherwise, text -> {
            Duration duration = Schedule.Words.duration(text);
            if (duration.isNegative()) throw new IllegalArgumentException("it is negative");
            return duration;
        });
    }

    private Duration positive(String key, String otherwise) {
        Duration duration = duration(key, otherwise);
        if (duration.toMillis() < 1) throw new IllegalStateException(key + "=" + duration + " cannot be used: at least 1ms");
        return duration;
    }

    // ------------------------------------------------------------------ without a Summer application

    /**
     * The scheduler on its own, for a program that is not a Summer application:
     * <pre>{@code
     * Jobs jobs = Jobs.builder()
     *         .database(dataSource)                                   // or leave it out: in memory
     *         .repeat("purge", "daily 03:00", this::purge)
     *         .repeat("sync", "every 10m", JobOptions.NONE.retry(3, "30s"), this::sync)
     *         .oneShot("close-journal", Closure.class, closeJournal)
     *         .start();
     * }</pre>
     * It reads no configuration file. {@link #close} stops it; its threads do not keep the program alive.
     */
    public static Builder builder() { return new Builder(); }

    /** @see Jobs#builder() */
    public static final class Builder {
        private final Map<String, String> settings = new HashMap<>();
        private final List<Consumer<Jobs>> jobs = new ArrayList<>();
        private JobStore store;
        private Json77 json;
        private final Map<String, DaysOff> daysOff = new HashMap<>();
        private Consumer<JobFailed> failures = failed -> { };
        private Consumer<JobSucceeded> successes = succeeded -> { };

        private Builder() { }

        /** Keeps the jobs in this database, in the table {@code summer_jobs}, created if missing. */
        public Builder database(DataSource source) { return store(JdbcJobStore.of(source, true)); }

        public Builder store(JobStore store) {
            this.store = store;
            return this;
        }

        /** One of the properties that {@link Scheduler} lists: {@code set("scheduler.zone", "Europe/Rome")}. */
        public Builder set(String property, String value) {
            if (!property.startsWith("scheduler.")) throw new IllegalArgumentException(property + " is not a property of the scheduler");
            if (property.equals("scheduler.pool")) throw new IllegalArgumentException("scheduler.pool is for applications: give database(...) the pool to use");
            settings.put(property, value);
            return this;
        }

        /** How the data of one-off jobs is written and read. */
        public Builder json(Json77 json) {
            this.json = json;
            return this;
        }

        /** Called after every run that threw or timed out, beside the log. */
        public Builder onFailure(Consumer<JobFailed> listener) {
            failures = listener;
            return this;
        }

        /** Called after every run that ended well. */
        public Builder onSuccess(Consumer<JobSucceeded> listener) {
            successes = listener;
            return this;
        }

        /** Days to leave out: {@code daysOff("holidays", ...)} is for {@code "daily 09:00 except holidays"}. */
        public Builder daysOff(String name, DaysOff days) {
            daysOff.put(name, days);
            return this;
        }

        /** @param schedule as {@link Schedule} writes it: {@code every 10m}, {@code daily 03:00}, {@code weekly mon 09:00} */
        public Builder repeat(String name, String schedule, Task action) { return repeat(name, schedule, JobOptions.NONE, action); }

        public Builder repeat(String name, String schedule, JobOptions options, Task action) {
            if (options.overlapping() && (options.lockName() != null || options.retries() > 0)) {
                throw new IllegalArgumentException(name + ": overlap goes with neither lock nor retry");
            }
            Schedule.parse(schedule);
            jobs.add(all -> all.repeat(named(name), schedule, options, action));
            return this;
        }

        public <D> Builder oneShot(String name, Class<D> data, OneShot<D> job) { return oneShot(name, data, JobOptions.NONE, job); }

        public <D> Builder oneShot(String name, Class<D> data, JobOptions options, OneShot<D> job) {
            if (options.overlapping() || options.startup()) {
                throw new IllegalArgumentException(name + ": overlap and atStartup are for repeating jobs");
            }
            jobs.add(all -> all.oneShot(named(name), data, options, job));
            return this;
        }

        private static String named(String name) {
            if (name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,149}")) return name;
            throw new IllegalArgumentException("'" + name + "' cannot name a job: letters, digits, dots, - and _, at most 150");
        }

        public Jobs start() {
            Jobs all = new Jobs(store == null ? new MemoryJobStore() : store, key -> Optional.ofNullable(settings.get(key)), event -> {
                if (event instanceof JobFailed failed) failures.accept(failed);
                else if (event instanceof JobSucceeded succeeded) successes.accept(succeeded);
            }, Optional.ofNullable(json));
            daysOff.forEach(all::daysOff);
            for (Consumer<Jobs> job : jobs) job.accept(all);
            all.start();
            return all;
        }
    }

    /** Stops as an application does: no new runs, and those under way get {@code scheduler.shutdown-wait}. */
    @Override public void close() { stop(); }

    // ------------------------------------------------------------------ control

    /**
     * Does what the application asks for in the transaction it is in, or at once if there is none. The scheduler looks when it
     * counts: a look before the commit finds nothing, and the next one may be long after. A store that cannot take part is asked
     * for real once the transaction has committed.
     *
     * @param given the store on a connection of the caller's, or null
     * @param work  says whether it changed anything
     */
    private boolean ask(JobStore given, Predicate<JobStore> work) {
        CurrentTransaction tx = CurrentTransaction.get();
        JobStore into = given != null ? given : store.here(tx, true);
        if (into != null) {
            if (!work.test(into)) return false;
            if (tx == null) wake.release();
            else tx.onCommit(wake::release);
            return true;
        }
        Held held = held(tx);
        if (!work.test(held)) return false;
        held.asked.add(work);
        return true;
    }

    private Held held(CurrentTransaction tx) {
        return tx.part(this, Held.class, () -> {
            Held held = new Held(store);
            tx.onCommit(() -> committed(held));
            return held;
        });
    }

    /** All at once for the dispatcher: a job scheduled and then cancelled must not start in between. */
    private void committed(Held held) {
        if (held.asked.isEmpty()) return;
        claiming.lock();
        try {
            for (Predicate<JobStore> work : held.asked) {
                try {
                    work.test(store);
                } catch (RuntimeException e) {
                    LOG.log(Level.ERROR, "a transaction has committed, but a job that it scheduled, changed or cancelled could not be written", e);
                }
            }
        } finally {
            claiming.unlock();
        }
        wake.release();
    }

    /** Stops a job from running until {@link #resume}, on every instance, and through restarts if the store keeps them. */
    public void pause(String name) { change(known(name), draft -> draft.paused = true); }

    private void change(Definition definition, Consumer<Draft> change) {
        ask(null, into -> {
            control(into, definition, change);
            return true;
        });
    }

    public void resume(String name) {
        Definition definition = known(name);
        ask(null, into -> {
            control(into, definition, draft -> {
                draft.paused = false;
                skipMissed(definition, draft, now());
            });
            if (definition.job() != null && definition.options().skipping()) {
                for (JobRow row : into.rows(name)) {
                    Draft draft = new Draft(row);
                    skipMissed(definition, draft, now());
                    if (draft.revision != row.revision()) into.replace(draft.row());   // if it fails, somebody has just rescheduled it
                }
            }
            return true;
        });
    }

    /** One extra run of a repeating job, as soon as it is free, whether or not it is paused. Asking twice is asking once. */
    public void runNow(String name) {
        Definition definition = known(name);
        if (definition.schedule() == null) throw new IllegalArgumentException(name + " is a one-off job: use its now(key, data)");
        change(definition, draft -> draft.requested = true);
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

    /** What is scheduled for each key of a {@link OneShot}: all of it, so not for a job with millions waiting. */
    public List<JobEntry> list(String name) {
        Definition definition = known(name);
        if (definition.job() == null) throw new IllegalArgumentException(name + " has no keys: list() tells about it");
        Instant now = now();
        return store.rows(name).stream().filter(row -> !row.key().isEmpty()).map(row -> new JobEntry(row.key(), row.schedule(), state(row, now),
                row.due(), row.lastStart(), row.lastEnd(), row.lastError())).toList();
    }

    /**
     * For tests, with {@code scheduler.manual=true}: moves the scheduler's clock forward, running on the way everything that
     * becomes due, one job at a time. {@code advance(Duration.ZERO)} runs what is due already.
     */
    public void advance(Duration by) {
        if (!manual) throw new IllegalStateException("advance needs scheduler.manual=true");
        Instant target = virtualNow.plus(by);
        for (int step = 0; step < 1_000_000; step++) {
            List<String> active = new ArrayList<>();
            Pass pass = claim(virtualNow, 1, active);
            List<Claim> claims = pass.claims();
            if (!claims.isEmpty()) {
                Thread thread = launch(claims.getFirst());
                join(thread, null);
                continue;
            }
            if (pass.moved() || pass.more()) continue;
            Optional<Instant> next = store.nextDue(active, virtualNow);
            if (next.isPresent() && !next.get().isAfter(target)) virtualNow = next.get();
            else if (virtualNow.isBefore(target)) virtualNow = target;   // look once more: a lease may have run out by then
            else return;
        }
        throw new IllegalStateException("advance(" + by + ") did not finish after a million steps");
    }

    // ------------------------------------------------------------------ definitions

    void daysOff(String name, DaysOff days) {
        if (daysOff.put(name, days) != null) throw new IllegalStateException("two days off are named " + name);
    }

    void repeat(String name, String schedule, JobOptions options, Task action) {
        String written = settings.apply("scheduler.jobs." + name + ".schedule").orElse(schedule);
        Schedule parsed;
        try {
            parsed = Adjusted.bound(Schedule.parse(written), daysOff::get);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("scheduler.jobs." + name + ".schedule: " + e.getMessage(), e);
        }
        if (enabled(name)) define(new Definition(name, parsed, action, null, null, options));
    }

    <D> void oneShot(String name, Class<D> type, JobOptions options, OneShot<D> job) {
        job.bind(this, name);   // even when disabled here: the run is stored, for an instance that does run it
        if (enabled(name)) define(new Definition(name, null, null, job, type, options));
    }

    private boolean enabled(String name) { return setting("scheduler.jobs." + name + ".enabled", "true", Converters.BOOLEAN.parse()); }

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
        control(store, definition, draft -> {
            Schedule schedule = definition.schedule();
            if (schedule == null) return;
            Instant now = now();
            if (!schedule.toString().equals(draft.schedule) || draft.due == null) {
                draft.schedule = schedule.toString();
                draft.due = first(definition, now);
                draft.planned = null;
                draft.attempts = 0;
                draft.revision++;   // another instance may be running it by the old schedule: the new time stands
            } else {
                skipMissed(definition, draft, now);
            }
            if (options.startup()) draft.requested = true;
        });
    }

    /** As {@link #next}, without its days off if they cannot be told: that must not keep the application from starting. */
    private Instant first(Definition definition, Instant now) {
        try {
            return definition.schedule().first(now, zone);
        } catch (RuntimeException e) {
            if (!(definition.schedule() instanceof Adjusted adjusted)) throw e;
            LOG.log(Level.ERROR, "the first time of " + definition.name() + " is found without its days off", e);
            return adjusted.withoutDaysOff().first(now, zone);
        }
    }

    /** With {@link SkipMissed}, moves a time that has passed on to the next one, unless a run is busy with it. */
    private void skipMissed(Definition definition, Draft draft, Instant now) {
        JobRow row = draft.row();
        if (!definition.options().skipping() || !repeats(definition, row) || row.due() == null || !row.due().isBefore(now.minus(LATE))
                || !row.free(now)) return;
        moveOn(definition, draft, now);
    }

    /** To the next time by the schedule, without a run. */
    private void moveOn(Definition definition, Draft draft, Instant now) {
        draft.due = upcoming(definition, draft.row(), true, now);
        draft.owner = null;     // one that died in the run that is skipped
        draft.leaseUntil = null;
        draft.planned = null;
        draft.attempts = 0;
        draft.revision++;
    }

    private static boolean repeats(Definition definition, JobRow row) { return definition.schedule() != null || row.schedule() != null; }

    /** The schedule of a row that repeats: the job's own, or the one given for this key. */
    private Schedule schedule(Definition definition, JobRow row) {
        return definition.schedule() != null ? definition.schedule() : schedule(row.schedule());
    }

    private Schedule schedule(String text) {
        Schedule known = parsed.get(text);
        if (known != null) return known;
        Schedule schedule = Adjusted.bound(Schedule.parse(text), daysOff::get);
        if (parsed.size() >= REMEMBERED) parsed.clear();
        parsed.put(text, schedule);
        return schedule;
    }

    /**
     * The next time by the schedule once this row's run has ended. While a retry waits, {@code due} is the retry's time, so the
     * schedule's own is kept in {@code planned}: the grid of an interval would move with every failure otherwise.
     */
    private Instant upcoming(Definition definition, JobRow row, boolean served, Instant now) {
        if (row.planned() != null) return row.planned().isAfter(now) ? row.planned() : next(definition, row, row.planned(), now);
        // a run that was asked for beside the schedule leaves its next time alone, unless that passed meanwhile
        return served || !row.due().isAfter(now) ? next(definition, row, row.due(), now) : row.due();
    }

    /**
     * Never throws, since the end of a run must be written whatever happens: if the days off cannot be told, as when they are
     * the application's and fail, or another version's and unknown here, the job goes on without them. Null if the schedule
     * itself cannot be read; the job then stops.
     */
    private Instant next(Definition definition, JobRow row, Instant due, Instant now) {
        try {
            return schedule(definition, row).next(due, now, zone);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "the next time of " + definition.name() + " " + printed(row.key()) + " is found without its days off", e);
        }
        try {
            Schedule schedule = definition.schedule() != null ? definition.schedule() : Schedule.parse(row.schedule());
            return (schedule instanceof Adjusted adjusted ? adjusted.withoutDaysOff() : schedule).next(due, now, zone);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "the schedule of " + definition.name() + " " + printed(row.key()) + " cannot be read: " + printed(row.schedule()), e);
            return null;
        }
    }

    /** Changes the row with the empty key, creating it first if need be. */
    private void control(JobStore into, Definition definition, Consumer<Draft> change) {
        for (int tries = 0; ; tries++) {
            Optional<JobRow> row = into.read(definition.name(), "");
            Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(definition.name(), ""));
            change.accept(draft);
            if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) return;
            if (into != store) contended(definition.name(), tries);
        }
    }

    // ------------------------------------------------------------------ one-off jobs

    JobStore store() { return store; }

    /** {@code given} is the store writing through a connection of the caller's, or null, also in the next three. */
    void schedule(JobStore given, String name, Object key, Instant when, Object data) {
        String id = key(key);
        String stored = write(data);
        Instant due = time(when);
        ask(given, into -> {
            for (int tries = 0; ; tries++) {
                Optional<JobRow> row = into.read(name, id);
                Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(name, id));
                draft.due = due;
                draft.schedule = null;
                draft.planned = null;
                draft.data = stored;
                draft.revision++;
                draft.attempts = 0;
                draft.lastError = null;
                if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) return true;
                contended(name, tries);
            }
        });
    }

    /** Asked for again with the same schedule, only the data changes: an application may say it at every start. */
    void repeat(JobStore given, String name, Object key, String schedule, Object data) {
        String id = key(key);
        String stored = write(data);
        if (schedule.length() > LONGEST_SCHEDULE) throw tooLong();
        Schedule wanted = Adjusted.bound(Schedule.parse(schedule), daysOff::get);
        String written = wanted.toString();     // may be longer: 9:00 is written 09:00
        if (written.length() > LONGEST_SCHEDULE) throw tooLong();
        ask(given, into -> {
            for (int tries = 0; ; tries++) {
                Optional<JobRow> row = into.read(name, id);
                Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(name, id));
                draft.data = stored;
                if (!written.equals(draft.schedule) || draft.due == null) {
                    draft.schedule = written;
                    draft.due = wanted.first(now(), zone);
                    draft.planned = null;
                    draft.revision++;
                    draft.attempts = 0;
                    draft.lastError = null;
                }
                if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) return true;
                contended(name, tries);
            }
        });
    }

    private static IllegalArgumentException tooLong() { return new IllegalArgumentException("a schedule is at most " + LONGEST_SCHEDULE + " characters"); }

    /** A write that keeps losing is in a transaction that cannot see the winner's row: say so instead of spinning. */
    private static void contended(String name, int tries) {
        if (tries > 100) throw new IllegalStateException("cannot schedule " + name + ": the row keeps changing, or this transaction "
                + "cannot see the change (use READ COMMITTED)");
    }

    boolean scheduleNow(JobStore given, String name, Object key, Object data) {
        String id = key(key);
        String stored = write(data);
        return ask(given, into -> {
            for (int tries = 0; ; tries++) {
                Instant now = now();
                Optional<JobRow> row = into.read(name, id);
                // a run under way keeps its due time, so this covers it, unless it was cancelled: then a new one may queue behind
                if (row.isPresent() && row.get().due() != null) return false;
                Draft draft = row.map(Draft::new).orElseGet(() -> new Draft(name, id));
                draft.due = now;
                draft.schedule = null;
                draft.planned = null;
                draft.data = stored;
                draft.revision++;
                draft.attempts = 0;
                draft.lastError = null;
                if (row.isPresent() ? into.replace(draft.row()) : into.insert(draft.row())) return true;
                contended(name, tries);
            }
        });
    }

    boolean cancel(JobStore given, String name, Object key) {
        String id = key(key);
        return ask(given, into -> {
            for (int tries = 0; ; tries++) {
                Optional<JobRow> row = into.read(name, id);
                if (row.isEmpty()) return false;
                if (row.get().free(now())) {
                    if (into.delete(row.get())) return true;
                } else {
                    // running: keep the row, so that the key stays taken until the run ends
                    Draft draft = new Draft(row.get());
                    draft.due = null;
                    draft.schedule = null;
                    draft.planned = null;
                    draft.revision++;
                    if (into.replace(draft.row())) return true;
                }
                contended(name, tries);
            }
        });
    }

    Optional<JobState> state(String name, Object key) {
        Instant now = now();
        String id = key(key);
        CurrentTransaction tx = CurrentTransaction.get();
        JobStore from = store.here(tx, false);
        return (from != null ? from : held(tx)).read(name, id).map(row -> state(row, now));
    }

    private static JobState state(JobRow row, Instant now) {
        return !row.free(now) ? JobState.RUNNING : row.due() != null ? JobState.WAITING : JobState.FAILED;
    }

    /** In milliseconds, as a database keeps it, and never earlier than asked. */
    private static Instant time(Instant when) {
        if (when.isAfter(LATEST)) throw new IllegalArgumentException("a job cannot wait until " + when + "; to forget it, cancel it");
        if (when.isBefore(Instant.EPOCH)) return Instant.EPOCH;
        return Instant.ofEpochMilli(when.plusNanos(999_999).toEpochMilli());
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
        since = now();
        for (Definition definition : definitions.values()) register(definition);
        started = true;
        // two threads: a database that does not answer the renewal must not hold up a timeout
        timer = new ScheduledThreadPoolExecutor(2, Thread.ofPlatform().daemon().name("summer-jobs-timer-", 0).factory());
        timer.setRemoveOnCancelPolicy(true);   // or each run would leave its alarm behind until the time came
        if (manual) return;
        long beat = Math.max(1, lease.toMillis() / 3);
        timer.scheduleWithFixedDelay(this::renew, beat, beat, TimeUnit.MILLISECONDS);
        // not a virtual thread: jobs that compute without pause would keep it from ever being scheduled
        dispatcher = Thread.ofPlatform().daemon().name("summer-jobs").start(this::dispatch);
        if (!definitions.isEmpty()) Container.keepRunning();
    }

    private void dispatch() {
        while (!stopping) {
            Duration wait = poll;
            try {
                Instant now = now();
                List<String> active = new ArrayList<>();
                full = true;   // before counting: a run that ends from here on is one the count may have missed
                int free = maxRunning - running.size();
                Pass pass = claim(now, free, active);
                for (Claim claim : pass.claims()) if (!closed) launch(claim);
                full = pass.claims().size() >= free;
                if (pass.more()) continue;
                if (pass.missed() && wait.compareTo(MISSED) > 0) wait = MISSED;
                Optional<Instant> next = store.nextDue(active, now);
                if (next.isPresent() && Duration.between(now, next.get()).compareTo(wait) < 0) wait = Duration.between(now, next.get());
            } catch (Throwable e) {   // whatever it was, an application whose jobs silently stopped is worse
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

    /**
     * What one look at the store gave.
     *
     * @param more   there was more than could be read at once, or what was read is held by others: look again
     * @param missed something due went to another instance, or is part of a transaction that is still open: look again soon
     * @param moved  some went on to their next time without a run
     */
    private record Pass(List<Claim> claims, boolean more, boolean missed, boolean moved) { }

    /** @param active is filled with the names this instance runs and that are not paused */
    private Pass claim(Instant now, int free, List<String> active) {
        claiming.lock();
        try {
            return claimDue(now, free, active);
        } finally {
            claiming.unlock();
        }
    }

    private Pass claimDue(Instant now, int free, List<String> active) {
        boolean unlocked = crowded;
        crowded = false;
        Map<String, JobRow> candidates = new LinkedHashMap<>();
        active.addAll(definitions.keySet());
        for (JobRow control : store.controls(definitions.keySet())) {
            if (control.paused()) active.remove(control.name());
            if (!unlocked && control.free(now) && (control.requested() || diedBesideTheSchedule(control, now))) candidates.put(control.name() + "\n", control);
        }
        if (free <= 0) return new Pass(List.of(), false, false, false);
        // a backlog waiting for a lock that is held would otherwise fill the batch, and nothing else would get a turn
        Set<String> locked = locked(now);
        List<String> ready = new ArrayList<>(active);
        ready.removeIf(name -> locked.contains(definitions.get(name).options().lockName()));
        int limit = Math.min(free, MOST_AT_ONCE) + SPARE;
        List<JobRow> due = new ArrayList<>();
        // each rank is asked for by itself, so that a long queue of unimportant work cannot hide what is important
        for (int rank : ready.stream().map(this::rank).distinct().sorted(Comparator.reverseOrder()).toList()) {
            if (due.size() == limit) break;
            List<String> names = ready.stream().filter(name -> rank(name) == rank).toList();
            due.addAll(unlocked ? store.dueUnlocked(names, now, limit - due.size()) : store.due(names, now, limit - due.size()));
        }
        for (JobRow row : due) candidates.putIfAbsent(row.name() + "\n" + row.key(), row);
        List<Map.Entry<String, JobRow>> ordered = new ArrayList<>(candidates.entrySet());
        ordered.sort(Comparator.comparing(candidate -> -(long) rank(candidate.getValue().name())));

        boolean moved = false;
        List<Claim> claims = new ArrayList<>();
        List<Draft> drafts = new ArrayList<>();
        List<Claim> wanted = new ArrayList<>();
        for (Map.Entry<String, JobRow> candidate : ordered) {
            if (claims.size() + wanted.size() == free || stopping) break;
            JobRow row = candidate.getValue();
            Definition definition = definitions.get(row.name());
            Claim running = this.running.get(candidate.getKey());
            if (running != null && !definition.options().overlapping()) continue;   // ours, even if its lease ran out
            if (leftOut(definition, row, now)) {
                Draft draft = new Draft(row);
                moveOn(definition, draft, now);
                drafts.add(draft);
                wanted.add(null);   // written with the claims, but not one
                moved = true;
                continue;
            }
            String lock = definition.options().lockName();
            if (lock == null) {
                want(definition, row, now, drafts, wanted);
            } else if (locked.add(lock)) {   // one try for each lock: whether it works or not, it is taken now
                try {
                    claimLocked(definition, row, lock, now).ifPresent(claims::add);
                } catch (RuntimeException e) {
                    if (claims.isEmpty()) throw e;   // or else what is claimed already must still be started
                    LOG.log(Level.WARNING, "cannot claim " + row.name() + "; trying again", e);
                    break;
                }
            }
        }
        boolean missed = unlocked || crowded;
        try {
            boolean[] won = store.replaceAll(drafts.stream().map(Draft::row).toList());
            for (int i = 0; i < won.length; i++) {
                if (!won[i]) {
                    missed = true;
                    crowded |= due.size() == limit;
                } else if (wanted.get(i) != null) claims.add(wanted.get(i));
            }
        } catch (RuntimeException e) {
            if (claims.isEmpty()) throw e;   // or else what is claimed already must still be started
            LOG.log(Level.WARNING, "cannot claim jobs; trying again", e);
            missed = true;
        }
        crowded &= !unlocked && claims.size() < free;   // never twice in a row: the next look may have to wait a moment
        return new Pass(claims, crowded || due.size() == limit && (moved || !claims.isEmpty()) && claims.size() < free, missed, moved);
    }

    /** A run that somebody asked for, on an instance that is gone: the next time by the schedule says nothing of it. */
    private static boolean diedBesideTheSchedule(JobRow control, Instant now) {
        return control.owner() != null && control.due() != null && control.due().isAfter(now);
    }

    private int rank(String name) { return definitions.get(name).options().rank(); }

    /** A time by the schedule that is not to run: on a day off, or missed while the application was off, with {@link SkipMissed}. */
    private boolean leftOut(Definition definition, JobRow row, Instant now) {
        if (row.requested() || row.owner() != null || row.planned() != null || row.due() == null || !repeats(definition, row)) return false;
        if (definition.job() != null && definition.options().skipping() && row.due().isBefore(since.minus(LATE))) return true;
        try {
            return schedule(definition, row) instanceof Adjusted adjusted && adjusted.off(row.due(), zone);
        } catch (RuntimeException e) {
            return false;   // it runs, and what is wrong is said when its next time is looked for
        }
    }

    /** The locks that are held: on any instance by its row, and by our own runs even if a pause let their lease run out. */
    private Set<String> locked(Instant now) {
        Set<String> locked = new HashSet<>();
        if (definitions.values().stream().allMatch(d -> d.options().lockName() == null)) return locked;
        for (JobRow row : store.rows(LOCK)) if (!row.free(now)) locked.add(row.key());
        for (Claim claim : running.values()) if (claim.lock() != null) locked.add(claim.lock());
        return locked;
    }

    private Optional<Claim> claimLocked(Definition definition, JobRow row, String lock, Instant now) {
        List<Draft> drafts = new ArrayList<>();
        List<Claim> wanted = new ArrayList<>();
        want(definition, row, now, drafts, wanted);
        if (wanted.isEmpty() || !lock(lock, wanted.getFirst().owner, now)) return Optional.empty();
        if (store.replaceAll(List.of(drafts.getFirst().row()))[0]) return Optional.of(wanted.getFirst());
        unlock(lock, wanted.getFirst().owner);
        crowded = true;
        return Optional.empty();
    }

    /** Adds the claim of this row and what must be written for it to hold, unless its runs keep dying. */
    private void want(Definition definition, JobRow row, Instant now, List<Draft> drafts, List<Claim> wanted) {
        String owner = instance + "/" + runs.incrementAndGet();
        boolean scheduled = row.due() != null && !row.due().isAfter(now);
        Draft draft = new Draft(row);
        draft.requested = false;
        draft.lastStart = now;
        if (definition.options().overlapping()) {
            // nothing holds the row: the next time is set now, and the run is on its own
            if (scheduled) draft.due = next(definition, row, row.due(), now);
        } else {
            if (row.owner() != null) {
                // the run that held it never ended: its instance died, perhaps because of this very job
                draft.attempts = row.attempts() + 1;
                if (draft.attempts > DEATHS + definition.options().retries()) {
                    giveUp(definition, row, draft, now);
                    return;
                }
            }
            draft.owner = owner;
            draft.leaseUntil = now.plus(lease);
        }
        drafts.add(draft);
        wanted.add(new Claim(definition, owner, scheduled, draft.row().next(), System.nanoTime() + lease.toNanos()));
    }

    private void giveUp(Definition definition, JobRow row, Draft draft, Instant now) {
        draft.owner = null;
        draft.leaseUntil = null;
        draft.lastEnd = now;
        draft.lastError = "given up: " + (draft.attempts - 1) + " runs in a row never ended";
        if (!repeats(definition, row)) {
            draft.due = null;
        } else {
            draft.due = upcoming(definition, row, false, now);
            draft.planned = null;
            draft.attempts = 0;
        }
        if (store.replace(draft.row())) {
            LOG.log(Level.ERROR, "{0} {1}: {2}", definition.name(), printed(row.key()), draft.lastError);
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
        ScheduledFuture<?> alarm = limit == null || limit.compareTo(LONGEST_LIMIT) > 0 ? null : timer.schedule(() -> {
            synchronized (claim) {
                if (claim.done) return;
                claim.timedOut = true;
                claim.thread.interrupt();
            }
        }, limit.toNanos(), TimeUnit.NANOSECONDS);
        Throwable failure = null;
        long began = System.nanoTime();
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
        boolean look = true;
        try {
            look = finish(claim, failure, Duration.ofNanos(System.nanoTime() - began));
        } catch (Throwable e) {
            LOG.log(Level.ERROR, "cannot record the end of " + claim.definition.name() + "; it runs again when its lease ends", e);
        } finally {
            running.remove(runningId(claim));
            // a job that is done and gone changes nothing for the others, unless they waited for its place or its lock
            if (look || full || claim.lock() != null) wake.release();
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
        try {
            return owns(claim, claim.definition.name(), claim.key) && (claim.lock() == null || owns(claim, LOCK, claim.lock()));
        } catch (RuntimeException e) {
            // the store does not answer: nobody can have taken it before the lease ends
            return claim.heldUntil - System.nanoTime() > 0;
        }
    }

    private boolean owns(Claim claim, String name, String key) {
        return store.read(name, key).map(row -> claim.owner.equals(row.owner())).orElse(false);
    }

    /**
     * Records the end of a run, for as long as it takes: if the database is away, a job that did its work would be done again
     * otherwise. True if the row is still there, and so may be due.
     */
    private boolean finish(Claim claim, Throwable failure, Duration took) {
        long pause = 100;
        End end = null;
        for (int tries = 1; ; tries++) {
            try {
                if (end == null) end = record(claim, tries == 1 ? claim.row : null, failure);
                if (claim.lock() != null) unlock(claim.lock(), claim.owner);
                tell(claim, end, failure, took);   // last: a slow listener keeps neither the row nor the lock
                return end.stays();
            } catch (RuntimeException e) {
                if (manual || claim.abandoned) throw e;
                if (tries % 10 == 1) LOG.log(Level.WARNING, "cannot record the end of " + claim.definition.name() + " yet; trying on", e);
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException interrupted) {
                    throw e;
                }
                pause = Math.min(pause * 2, 2000);
            }
        }
    }

    /** How a run's end was written. {@code attempt} is 0 if it is not to be told: it was cut short, or is no longer ours. */
    private record End(boolean stays, int attempt, boolean retry) { }

    /** @param known the row as we last saw it, or null to read it; if it has changed since, the write fails and it is read */
    private End record(Claim claim, JobRow known, Throwable failure) {
        Definition definition = claim.definition;
        JobOptions options = definition.options();
        while (true) {
            JobRow row = known != null ? known : store.read(definition.name(), claim.key).orElse(null);
            known = null;
            if (row == null) return new End(false, 0, false);
            Draft draft = new Draft(row);
            Instant now = now();
            if (!options.overlapping()) {
                if (!claim.owner.equals(row.owner())) {
                    LOG.log(Level.WARNING, "{0} was taken over while it ran here: nothing is recorded", definition.name());
                    return new End(true, 0, false);
                }
                draft.owner = null;
                draft.leaseUntil = null;
            }
            draft.lastEnd = now;
            boolean abandoned = claim.abandoned && failure != null;
            boolean retry = false;
            boolean repeats = repeats(definition, row);
            int attempt = abandoned ? 0 : row.attempts() + 1;
            if (row.revision() != claim.revision) {
                // rescheduled or cancelled while it ran: the new time stands
                if (definition.job() != null && row.due() == null) {
                    if (store.delete(row)) return new End(false, attempt, false);
                    continue;
                }
                if (definition.job() == null) draft.lastError = failure == null ? null : message(failure);
            } else if (abandoned) {
                // shutting down cut it short: leave it as it was, to run again
                if (!claim.scheduled) draft.requested = true;
            } else if (failure == null) {
                draft.attempts = 0;
                draft.lastError = null;
                if (!repeats) {
                    if (store.delete(row)) return new End(false, attempt, false);
                    continue;
                }
                if (!options.overlapping()) {
                    draft.due = upcoming(definition, row, claim.scheduled, now);
                    draft.planned = null;
                    if (draft.due == null) draft.lastError = UNREADABLE;
                }
            } else {
                draft.attempts = row.attempts() + 1;
                draft.lastError = message(failure);
                Instant again = draft.attempts > options.retries() ? null
                        : now.plus(options.retryAfter().multipliedBy(1L << Math.min(draft.attempts - 1, 20)));
                retry = again != null;
                if (!repeats) {
                    draft.due = again;
                } else if (options.overlapping()) {
                    draft.attempts = 0;     // the next run is not another try of this one
                } else {
                    Instant next = upcoming(definition, row, claim.scheduled, now);
                    retry = again != null && next != null && again.isBefore(next);
                    draft.due = retry ? again : next;
                    draft.planned = retry ? next : null;
                    if (!retry) draft.attempts = 0;
                }
            }
            // of an overlapping job this is only the record of the last run: if another wrote first, that one stands
            if (store.replace(draft.row()) || options.overlapping()) return new End(true, attempt, retry);
        }
    }

    @Override public void measure(Metrics metrics) {
        metrics.describe("job_duration_seconds", "runs of a job and how long they took");
        metrics.gauge("jobs_running", running::size);
        this.metrics = metrics;
    }

    private void tell(Claim claim, End end, Throwable failure, Duration took) {
        if (end.attempt() == 0) return;
        String name = claim.definition.name();
        Metrics seen = metrics;
        if (seen != null) seen.timer("job_duration", "job", name, "outcome", failure == null ? "succeeded" : "failed").record(took);
        if (failure != null) {
            String what = "job " + name + (claim.key.isEmpty() ? "" : " [" + printed(claim.key) + "]") + " failed, attempt " + end.attempt();
            try {
                LOG.log(end.retry() ? Level.WARNING : Level.ERROR, what + (end.retry() ? ", will retry" : ""), failure);
            } catch (RuntimeException e) {   // an exception that cannot be printed
                LOG.log(Level.ERROR, what + ": " + message(failure));
            }
        }
        try {
            events.accept(failure == null ? new JobSucceeded(name, claim.key, end.attempt(), took)
                    : new JobFailed(name, claim.key, end.attempt(), failure, end.retry()));
        } catch (Throwable e) {   // the listener's trouble, not the job's: its state is written
            LOG.log(Level.ERROR, "a listener for the end of " + name + " threw", e);
        }
    }

    /** For a log: a key may be made of what a user typed, which must not write lines of its own. */
    static String printed(String text) {
        if (text == null || text.chars().noneMatch(Jobs::breaksLines)) return text;
        StringBuilder out = new StringBuilder(text);
        for (int i = 0; i < out.length(); i++) if (breaksLines(out.charAt(i))) out.setCharAt(i, '?');
        return out.toString();
    }

    private static boolean breaksLines(int c) { return Character.isISOControl(c) || c == 0x2028 || c == 0x2029; }

    /** What the row keeps. It must fit and be text a database takes, or the end of the run could never be written. */
    static String message(Throwable failure) {
        String text = failure.getClass().getSimpleName();
        try {
            if (failure.getMessage() != null) text += ": " + failure.getMessage();
        } catch (RuntimeException | StackOverflowError e) {
            text += " (its message cannot be read)";
        }
        StringBuilder out = new StringBuilder(Math.min(text.length(), 1000));
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);   // half a surrogate pair comes back alone
            i += Character.charCount(c);
            if (c == 0 || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) c = '?';
            if (out.length() + Character.charCount(c) > 1000) break;
            out.appendCodePoint(c);
        }
        return out.toString();
    }

    /** Extends the leases of the runs under way. */
    private void renew() {
        long until = System.nanoTime() + lease.toNanos();
        Map<Claim, JobRow> rows = new LinkedHashMap<>();
        try {
            for (Claim claim : running.values()) {
                if (claim.definition.options().overlapping() || claim.done) continue;
                store.read(claim.definition.name(), claim.key).filter(row -> claim.owner.equals(row.owner())).ifPresent(row -> rows.put(claim, row));
                if (!rows.containsKey(claim)) lost(claim);
            }
            Instant leaseUntil = now().plus(lease);
            List<Claim> claims = new ArrayList<>(rows.keySet());
            boolean[] written = store.replaceAll(rows.values().stream().map(row -> {
                Draft draft = new Draft(row);
                draft.leaseUntil = leaseUntil;
                return draft.row();
            }).toList());
            for (int i = 0; i < written.length; i++) if (written[i]) renewed(claims.get(i), until);
            for (int i = 0; i < written.length; i++) if (!written[i]) renew(claims.get(i));
        } catch (Throwable e) {   // thrown on, it would end the renewals for good
            LOG.log(Level.WARNING, "cannot renew the leases of the running jobs", e);
        }
    }

    /** One whose row changed just then, or is part of somebody's open transaction. */
    private void renew(Claim claim) {
        long until = System.nanoTime() + lease.toNanos();
        try {
            if (extend(claim.definition.name(), claim.key, claim.owner)) renewed(claim, until);
            else lost(claim);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "cannot renew the lease of " + claim.definition.name(), e);
        }
    }

    private void renewed(Claim claim, long until) {
        if (claim.lock() == null || extend(LOCK, claim.lock(), claim.owner)) claim.heldUntil = until;
        else lost(claim);
    }

    private void lost(Claim claim) {
        if (claim.done || claim.lost) return;   // a run that has just ended gave the row up itself
        claim.lost = true;
        LOG.log(Level.WARNING, "the lease of {0} was lost: another instance may run it", claim.definition.name());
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
        closed = true;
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
