package io.github.b077as.summer.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The running application. Generated wiring fills it through {@code add/lazy/each/perRequest/onStart/onServe/onJobs/onStop/listen};
 * application code and tests read components with {@link #get}. Created by {@link Summer}.
 */
public final class Container implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(Container.class.getName());

    /** Bound while a container is building or starting components. */
    private static final ScopedValue<Container> CURRENT = ScopedValue.newInstance();

    /** An event listener method. */
    @FunctionalInterface
    public interface Listener<E> {
        void on(E event) throws Exception;
    }

    private record Entry(String name, List<Class<?>> types, Supplier<?> instance) { }

    /** What to do for one component at shutdown. */
    private static final class Closer {
        final Object component;
        Task task;
        boolean explicit;
        Closer(Object component, Task task) { this.component = component; this.task = task; }
    }

    private record Starter(String name, Task task) { }

    private final Settings settings;
    private final Events events = new Events();
    private String eventStore = "memory";
    private Duration eventPoll;
    private String cacheStore = "memory";
    private boolean cacheOn = true;
    private final Caches caches = new Caches();
    private boolean createEvents;
    private final List<Entry> entries = new CopyOnWriteArrayList<>();
    private final List<String> configProblems = new ArrayList<>();
    private final List<String> boundPrefixes = new ArrayList<>();
    private final List<Closer> closers = new ArrayList<>();
    private final List<Starter> starters = new ArrayList<>();
    /** Run after all of {@link #starters}: what opens the application to the outside. */
    private final List<Starter> servers = new ArrayList<>();
    /** Run last, when the ports are open: a port that is taken then ends the start before any job has run. */
    private final List<Starter> jobs = new ArrayList<>();
    private final ReentrantLock lifecycle = new ReentrantLock();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final CountDownLatch startOver = new CountDownLatch(1);
    /** How long a shutdown waits for a start that is going on, before it closes what there is. */
    private static final Duration START_GRACE = Duration.ofSeconds(5);
    /** Who is starting the application, while a shutdown hook is there to close it. */
    private Thread startingThread;
    /** The program was told to stop. */
    private volatile boolean stopRequested;
    /** From here on what registers a {@code @PostInit} is a lazy component that somebody waits for: all others have. */
    private volatile boolean starting;
    private boolean closed;
    private Thread shutdownHook;
    /** A component is at work in the background. */
    private boolean busy;
    /** Started by {@link Summer#run}: the program is this application. */
    private boolean program;
    private Thread keeper;

    Container(Settings settings) {
        this.settings = settings;
        entries.add(new Entry("settings", List.of(Settings.class), () -> settings));
        entries.add(new Entry("events", List.of(Events.class), () -> events));
        entries.add(new Entry("caches", List.of(Caches.class), () -> caches));
    }

    public Settings settings() { return settings; }

    public Events events() { return events; }

    /**
     * For library code that an application calls while it is being wired, such as a builder that takes its default from
     * the application's components. Empty outside component construction and {@code @PostInit} (a request handler, a plain
     * {@code main}), and when there is no such component.
     */
    public static <T> Optional<T> current(Class<T> type) {
        if (!CURRENT.isBound()) return Optional.empty();
        Container c = CURRENT.get();
        return c.matching(type).isEmpty() ? Optional.empty() : Optional.of(c.get(type));
    }

    /**
     * As {@link #current(Class)}, for the component of that name among several. It finds {@code blogPool} of a further database too,
     * which asking by type alone leaves out.
     */
    public static <T> Optional<T> current(Class<T> type, String name) {
        if (!CURRENT.isBound()) return Optional.empty();
        return CURRENT.get().entries.stream().filter(e -> e.name().equals(name) && (e.types().isEmpty() || e.types().contains(type)))
                .map(e -> e.instance().get()).filter(type::isInstance).map(type::cast).findFirst();
    }

    /**
     * For a component that works in the background, such as a queue reader, to call in its {@code @PostInit} or constructor: the
     * program then stays up until the application is closed, though {@code main} has ended. The web server and the scheduler do.
     * It counts for an application started with {@link Summer#run}, and does nothing anywhere else.
     */
    public static void keepRunning() {
        if (!CURRENT.isBound()) return;
        Container c = CURRENT.get();
        c.lifecycle.lock();
        try {
            c.busy = true;
            c.keep();
        } finally {
            c.lifecycle.unlock();
        }
    }

    /** For generated code: something is missing that a program needs, and a test may well do without. */
    public void missing(String what) { missing = what; }

    /** From now on the program lasts as long as this does, if there is something for it to do. */
    void isTheProgram() {
        if (missing != null) LOG.log(System.Logger.Level.WARNING, missing);
        lifecycle.lock();
        try {
            program = true;
            busy |= when("summer.keep-alive", "");
            keep();
        } finally {
            lifecycle.unlock();
        }
    }

    private String missing;

    /** All other threads are daemons, which Java does not wait for. */
    private void keep() {
        if (!program || !busy || closed || keeper != null) return;
        keeper = Thread.ofPlatform().daemon(false).name("summer-keep-alive").start(() -> {
            while (true) {
                try {
                    stopped.await();
                    return;
                } catch (InterruptedException notOurs) {
                    // only closing ends it
                }
            }
        });
    }

    /** Runs {@code work} with this container as the one {@link #current} reads. */
    <T, X extends Throwable> T within(ScopedValue.CallableOp<T, X> work) throws X {
        return ScopedValue.where(CURRENT, this).call(work);
    }

    // ---------------------------------------------------------------- used by generated code

    /** A binder for one {@code @Config} prefix. */
    public Binder bind(String prefix) {
        boundPrefixes.add(prefix);
        return new Binder(settings, prefix, configProblems);
    }

    /** Fails with every configuration problem at once, before any component is built. */
    public void checkConfig() {
        Binder shared = bind("events");
        eventStore = shared.value("store", Converters.STRING, "memory");
        eventPoll = shared.value("poll", Converters.DURATION, "250ms");
        Boolean create = shared.value("jdbc.create-tables", Converters.BOOLEAN, "true");
        createEvents = create != null && create;
        Binder kept = bind("cache");
        cacheStore = kept.value("store", Converters.STRING, "memory");
        Boolean cache = kept.value("enabled", Converters.BOOLEAN, "true");
        cacheOn = cache == null || cache;
        if (eventPoll != null && (eventPoll.toMillis() < 10 || eventPoll.toMinutes() >= 1)) configProblems.add("events.poll: from 10ms to under a minute");
        if (!configProblems.isEmpty()) throw new ConfigException(configProblems);
        for (String unknown : settings.unusedUnder(boundPrefixes)) LOG.log(System.Logger.Level.WARNING, "unknown configuration key: {0}", unknown);
    }

    public boolean when(String property, String is) {
        String v = settings.get(property).orElse(null);
        if (v == null) return false;
        return is.isEmpty() ? !v.equalsIgnoreCase("false") : v.equals(is);
    }

    public boolean profile(String name) { return settings.profiles().contains(name); }

    /** The non-null components, in the given order: conditional components that are off are left out. */
    @SafeVarargs
    public final <T> List<T> list(T... components) {
        List<T> out = new ArrayList<>(components.length);
        for (T component : components) if (component != null) out.add(component);
        return List.copyOf(out);
    }

    /** Registers a built singleton. An {@link AutoCloseable} component is closed at shutdown unless it has {@code @PreDispose} methods. */
    public <T> T add(String name, T component, Class<?>... types) {
        if (component == null) throw new WiringException("the factory for component '" + name + "' returned null");
        entries.add(new Entry(name, List.of(types), () -> component));
        track(component);
        return component;
    }

    private void track(Object component) {
        lifecycle.lock();
        try {
            for (Closer c : closers) if (c.component == component) return;   // one component exposed twice is closed once
            closers.add(new Closer(component, component instanceof AutoCloseable a ? a::close : null));
        } finally {
            lifecycle.unlock();
        }
    }

    /** Closes a component that could not start: now, and not again at the end. */
    private void discard(Object component, Throwable why) {
        Task close = null;
        lifecycle.lock();
        try {
            for (int i = closers.size() - 1; i >= 0; i--) if (closers.get(i).component == component) close = closers.remove(i).task;
        } finally {
            lifecycle.unlock();
        }
        try {
            if (close != null) close.run();
        } catch (Throwable e) {
            if (e != why) why.addSuppressed(e);
        }
    }

    /** Registers a singleton created on first use; {@code init} attaches its lifecycle methods and listeners. */
    public <T> Provider<T> lazy(String name, Supplier<T> factory, Consumer<T> init, Class<?>... types) {
        Lazy<T> lazy = new Lazy<>(() -> within(() -> {
            T component = factory.get();
            if (component == null) throw new WiringException("the factory for component '" + name + "' returned null");
            track(component);
            try {
                init.accept(component);
            } catch (Throwable e) {
                discard(component, e);      // whoever asks next gets a new one
                throw e;
            }
            return component;
        }));
        entries.add(new Entry(name, List.of(types), lazy::get));
        return lazy;
    }

    public <T> Provider<T> each(String name, Supplier<T> factory, Class<?>... types) {
        Provider<T> p = () -> within(factory::get);
        entries.add(new Entry(name, List.of(types), p::get));
        return p;
    }

    public <T> Provider<T> perRequest(String name, Supplier<T> factory, Consumer<T> onClose, Class<?>... types) {
        Object key = new Object();
        Provider<T> p = () -> RequestScope.get(key, () -> within(factory::get), onClose);
        entries.add(new Entry(name, List.of(types), p::get));
        return p;
    }

    /** Runs the task when the container starts, or now if it already does (a lazy component, before it is handed out). */
    public void onStart(String name, Task task) { register(starters, name, task); }

    /** As {@link #onStart}, but after all of those: for the web server, which lets requests in. */
    public void onServe(String name, Task task) { register(servers, name, task); }

    /** As {@link #onStart}, but after {@link #onServe}: for the jobs. */
    public void onJobs(String name, Task task) { register(jobs, name, task); }

    private void register(List<Starter> phase, String name, Task task) {
        if (starting) invoke("starting " + name, task);
        else phase.add(new Starter(name, task));
    }

    /** Replaces the default close of {@code component} with its {@code @PreDispose} methods, called in the order registered. */
    public void onStop(Object component, Task task) {
        lifecycle.lock();
        try {
            for (Closer c : closers) {
                if (c.component != component) continue;
                Task previous = c.explicit ? c.task : null;
                c.task = previous == null ? task : () -> {
                    previous.run();
                    task.run();
                };
                c.explicit = true;
                return;
            }
        } finally {
            lifecycle.unlock();
        }
    }

    /** Registers a {@link Shared} event with its JSON. */
    public <E> void share(Class<E> type, Function<E, String> write, Function<String, E> read) { events.share(type, write, read); }

    public <E> void listen(Class<E> type, int order, boolean async, Listener<E> listener) {
        events.subscribe(type, order, async, listener);
    }

    // ---------------------------------------------------------------- lifecycle

    /** Runs the {@code @PostInit} methods, then opens the server, then starts the jobs. False if the program was told to stop meanwhile. */
    boolean start() {
        events.open(sharedEvents());
        if (cacheOn) caches.open(sharedCaches());
        starting = true;
        for (List<Starter> phase : List.of(starters, servers, jobs)) {
            for (Starter starter : phase) {
                if (stopRequested) return false;
                invoke("starting " + starter.name(), starter.task());
            }
            phase.clear();
        }
        return !stopRequested;
    }

    /** Publishes {@link Started}. A program that is told to stop calls no further listener. */
    void announce() { events.announce(new Started(), () -> !stopRequested); }

    /** Null for {@code events.store=memory}. */
    private SharedEvents sharedEvents() {
        String store = eventStore.strip();
        if (store.equals("memory")) {
            if (events.sharing() && (elsewhere("security.store") || elsewhere("scheduler.store"))) {
                LOG.log(System.Logger.Level.INFO, "events: @Shared events stay on this server (events.store=memory). Several servers need events.store=database or redis");
            }
            return null;
        }
        Object source = store.equals("redis") ? null : DataSources.find(this, store);
        SharedEvents shared;
        if (source != null) {
            shared = DataSources.shared(source, eventPoll, createEvents);
        } else {
            RedisLink redis = redis("events.store", store, "memory nor database nor redis, nor the name of one of your databases (@Databases) or");
            source = redis;
            shared = new RedisEvents(redis);
        }
        closeBefore(source, shared, shared::close);
        return shared;
    }

    /** Closed after all that uses it, and before the {@code source} it writes to. */
    private void closeBefore(Object source, Object component, Task close) {
        lifecycle.lock();
        try {
            int at = 0;
            for (int i = 0; i < closers.size(); i++) if (closers.get(i).component == source) at = i + 1;
            closers.add(at, new Closer(component, close));
        } finally {
            lifecycle.unlock();
        }
    }

    /** Null for {@code cache.store=memory}. */
    private RedisLink sharedCaches() {
        String store = cacheStore.strip();
        if (store.equals("memory")) {
            if (caches.any() && (elsewhere("security.store") || elsewhere("scheduler.store") || elsewhere("events.store"))) {
                LOG.log(System.Logger.Level.INFO, "cache: what @Cached keeps stays on this server, and @Forgets counts for this server only (cache.store=memory). "
                        + "Several servers share it with cache.store=redis");
            }
            return null;
        }
        RedisLink redis = redis("cache.store", store, "memory nor redis, nor the name of one of your");
        closeBefore(redis, caches, caches::close);
        return redis;
    }

    /**
     * The one that a setting such as {@code cache.store} names: {@code redis}, or one of {@code @RedisServers}.
     *
     * @param others what else it could have been
     */
    private RedisLink redis(String setting, String name, String others) {
        for (Entry e : entries) {
            if ((e.name().equals("redis") && name.equals("redis") || e.name().equals(name + "Redis")) && e.instance().get() instanceof RedisLink found) return found;
        }
        throw new ConfigException(List.of(name.equals("redis") ? setting + "=redis needs Redis: add Redis.class, from summer-redis, to your @Use"
                : setting + "=" + name + " is neither " + others + " Redis servers (@RedisServers)"));
    }

    private boolean elsewhere(String key) { return !settings.get(key, "memory").strip().equals("memory"); }

    /** Apart, because a program without a database may run on a Java without {@code java.sql}. */
    private static final class DataSources {
        static Object find(Container c, String store) {
            List<Entry> all = c.matching(javax.sql.DataSource.class);
            if (store.equals("database")) {
                if (all.size() > 1) all = all.stream().filter(e -> e.name().equals("dataSource")).toList();
                if (all.size() != 1) {
                    throw new ConfigException(List.of("events.store=database needs a database: add Database.class, from summer-data, to your @Use, "
                            + "or provide a DataSource (of several, one named dataSource)"));
                }
                return all.getFirst().instance().get();
            }
            for (String name : List.of(store, store + "Pool")) {
                // by its name: blogPool of a further database is not listed as a DataSource
                for (Entry e : c.entries) if (e.name().equals(name) && e.instance().get() instanceof javax.sql.DataSource found) return found;
            }
            return null;
        }

        static SharedEvents shared(Object source, Duration poll, boolean create) { return new DatabaseEvents((javax.sql.DataSource) source, poll, create); }
    }

    private static void invoke(String what, Task task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new WiringException(what + " failed", e);
        }
    }

    /** From now on a program that is told to stop closes this application, however far {@code starter} has got with starting it. */
    void closeAtExitFrom(Thread starter) {
        startingThread = starter;
        shutdownHook = new Thread(this::closeAtExit, "summer-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    /** The start has ended, well or not. False if the program was told to stop meanwhile. */
    boolean startOver() {
        lifecycle.lock();
        try {
            startingThread = null;
            return !stopRequested;
        } finally {
            lifecycle.unlock();
            startOver.countDown();
        }
    }

    /** For the thread that was starting, when Java is ending: what comes after {@code Summer.run} would have no application to work with. */
    void awaitExit(Throwable failure) {
        LOG.log(System.Logger.Level.INFO, "told to stop while starting");
        if (failure != null) LOG.log(System.Logger.Level.DEBUG, "the start ended with", failure);
        while (true) {
            Thread.interrupted();      // it was interrupted to end the start, and would not park
            LockSupport.park(this);
        }
    }

    /**
     * Java ends when its hooks have. A start that is still going on is interrupted and waited for, so that no {@code @PreDispose} runs
     * beside a {@code @PostInit}. If another thread is closing already, that one is waited for, but not for ever: it may be waiting
     * for Java to end.
     */
    private void closeAtExit() {
        Thread starter;
        lifecycle.lock();
        try {
            stopRequested = true;
            starter = startingThread;
        } finally {
            lifecycle.unlock();
        }
        try {
            // one that called System.exit itself waits for this hook: it will not end its start
            if (starter != null && !exiting(starter)) {
                starter.interrupt();
                if (!startOver.await(START_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    LOG.log(System.Logger.Level.WARNING, "the start did not end when it was told to: closing what there is");
                }
            }
            close();
            if (!stopped.await(2, TimeUnit.MINUTES)) LOG.log(System.Logger.Level.WARNING, "the program ends before the application has closed");
        } catch (InterruptedException e) {
            close();
            Thread.currentThread().interrupt();
        }
    }

    private static boolean exiting(Thread thread) {
        for (StackTraceElement frame : thread.getStackTrace()) if (frame.getClassName().equals("java.lang.Shutdown")) return true;
        return false;
    }

    /** Stops and closes every component, newest first. A failure is logged and the others still run. Safe to call twice. */
    @Override public void close() {
        List<Closer> run;
        lifecycle.lock();
        try {
            if (closed) return;
            closed = true;
            run = new ArrayList<>(closers);
        } finally {
            lifecycle.unlock();
        }
        try {
            stop(run);
        } finally {
            stopped.countDown();        // whatever happened: the program waits for this
        }
    }

    private void stop(List<Closer> run) {
        events.close();
        for (int i = run.size() - 1; i >= 0; i--) {
            Task t = run.get(i).task;
            if (t == null) continue;
            try {
                t.run();
            } catch (Throwable e) {     // an Error too: the others have connections and jobs of their own to end
                LOG.log(System.Logger.Level.WARNING, "stopping " + run.get(i).component.getClass().getName() + " failed", e);
            }
        }
        if (shutdownHook != null && Thread.currentThread() != shutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException alreadyShuttingDown) {
                LOG.log(System.Logger.Level.DEBUG, "closing during JVM shutdown");
            }
        }
    }

    /** Blocks until {@link #close} has finished, for a {@code main} with something to do after that. Nothing else needs it: see {@link #keepRunning}. */
    public void await() throws InterruptedException { stopped.await(); }

    // ---------------------------------------------------------------- reading components

    /** The only component of the type. */
    public <T> T get(Class<T> type) {
        List<Entry> hits = matching(type);
        if (hits.isEmpty()) throw new NoSuchElementException("no component of type " + type.getName());
        if (hits.size() > 1) {
            throw new WiringException(hits.size() + " components of type " + type.getName() + " ("
                    + String.join(", ", hits.stream().map(Entry::name).toList()) + "): ask for one by name");
        }
        return type.cast(hits.getFirst().instance().get());
    }

    public <T> T get(Class<T> type, String name) {
        for (Entry e : matching(type)) if (e.name().equals(name)) return type.cast(e.instance().get());
        throw new NoSuchElementException("no component '" + name + "' of type " + type.getName());
    }

    /** Whether there is a component of the type, or several. */
    public boolean has(Class<?> type) { return !matching(type).isEmpty(); }

    private List<Entry> matching(Class<?> type) {
        return entries.stream().filter(e -> e.types().contains(type)).toList();
    }

    /** Components registered by the application (the built-in settings and events are not counted). */
    public int componentCount() { return entries.size() - 3; }
}
