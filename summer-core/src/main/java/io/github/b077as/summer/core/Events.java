package io.github.b077as.summer.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Typed events. {@link #publish} calls every {@link On} method whose parameter type matches, in {@link Order}.
 * Synchronous listeners run on the publishing thread and their failures reach the publisher. An event that is {@link Shared}
 * reaches the other servers of the application too.
 */
public final class Events implements Measured {
    private static final System.Logger LOG = System.getLogger(Events.class.getName());

    private record Subscription<E>(Class<E> type, int order, boolean async, Container.Listener<E> listener) {
        void deliver(Object event) throws Exception { listener.on(type.cast(event)); }
    }

    private record Kind<E>(Class<E> type, Function<E, String> write) {
        String text(Object event) { return write.apply(type.cast(event)); }
    }

    private final List<Subscription<?>> subscriptions = new CopyOnWriteArrayList<>();
    private final Map<Class<?>, Kind<?>> kinds = new ConcurrentHashMap<>();
    /** What to do with a text from another server, by the name it was sent under. */
    private final Map<String, Consumer<String>> receivers = new ConcurrentHashMap<>();
    /** Kinds whose listeners were seen to publish a shared event themselves. */
    private final Map<Class<?>, Boolean> chained = new ConcurrentHashMap<>();
    private volatile ExecutorService executor;
    private volatile SharedEvents others;
    private volatile boolean open;

    Events() { }

    /** Synchronized for lazy components, of which two may be created at once. */
    synchronized <E> void subscribe(Class<E> type, int order, boolean async, Container.Listener<E> listener) {
        int at = 0;
        while (at < subscriptions.size() && subscriptions.get(at).order() <= order) at++;
        subscriptions.add(at, new Subscription<>(type, order, async, listener));
        if (async && executor == null) executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("summer-event-", 0).factory());
    }

    <E> void share(Class<E> type, Function<E, String> write, Function<String, E> read) {
        kinds.put(type, new Kind<>(type, write));
        receive(type.getName(), text -> arrived(read.apply(text)));
    }

    private void receive(String name, Consumer<String> received) {
        if (name.length() > SharedEvents.MAX_NAME) throw new IllegalArgumentException("the name of a shared event has at most " + SharedEvents.MAX_NAME + " characters: " + name);
        if (receivers.putIfAbsent(name, received) != null) throw new IllegalStateException("two receivers of what is shared as " + name);
    }

    /** Whether an application has event types of its own to share. */
    boolean sharing() { return !kinds.isEmpty(); }

    void open(SharedEvents others) {
        this.others = others;
        open = true;
        if (others != null) others.start(this::received);
    }

    /** One from another server, on the one thread that these come on: whatever fails, the next one is waiting. */
    private void received(String name, String text) {
        Consumer<String> receiver = receivers.get(name);
        if (receiver == null) {     // of a newer or an older version of the application, or of another application
            LOG.log(System.Logger.Level.DEBUG, "nothing here receives the shared event {0}", name);
            return;
        }
        try {
            receiver.accept(text);
        } catch (Exception | StackOverflowError e) {
            LOG.log(System.Logger.Level.ERROR, "the shared event " + name + " of another server could not be handled", e);
        }
    }

    private void arrived(Object event) {
        for (Subscription<?> s : subscriptions) {
            if (!s.type().isInstance(event)) continue;
            if (s.async()) {
                later(s, event);
                continue;
            }
            try {
                s.deliver(event);
            } catch (Exception e) {
                failed(s, e);       // nobody here published it
            }
        }
    }

    public void publish(Object event) {
        if (event == null) throw new NullPointerException("event");
        if (!open) throw new IllegalStateException("events can be published from @PostInit onwards, not while components are being built");
        Kind<?> kind = kinds.get(event.getClass());
        if (kind == null) {
            deliver(event);
            return;
        }
        SharedEvents others = this.others;
        String text = others == null ? null : SharedEvents.checked(kind.type().getName(), kind.text(event));     // now: it may change until the commit
        if (others != null && others.receiving() && chained.putIfAbsent(event.getClass(), true) == null) {
            LOG.log(System.Logger.Level.WARNING, "a listener of a shared event publishes another one, " + event.getClass().getName()
                    + ": every server does so, and all of them get it once from each. Publish it where the first one is published");
        }
        Runnable happen = () -> {
            if (others != null) others.send(kind.type().getName(), text);
            deliver(event);
        };
        CurrentTransaction tx = CurrentTransaction.get();
        if (tx == null) happen.run();
        else tx.onCommit(happen);
    }

    private void deliver(Object event) {
        for (Subscription<?> s : subscriptions) if (s.type().isInstance(event)) deliver(s, event);
    }

    /** An event of this server only, to one listener after the other for as long as it is {@code wanted}. */
    void announce(Object event, BooleanSupplier wanted) {
        for (Subscription<?> s : subscriptions) {
            if (!wanted.getAsBoolean()) return;
            if (s.type().isInstance(event)) deliver(s, event);
        }
    }

    private void deliver(Subscription<?> s, Object event) {
        if (s.async()) {
            later(s, event);
            return;
        }
        try {
            s.deliver(event);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("listener for " + s.type().getName() + " failed", e);
        }
    }

    private void later(Subscription<?> s, Object event) {
        Runnable delivery = () -> {
            try {
                s.deliver(event);
            } catch (Exception e) {
                failed(s, e);
            }
        };
        try {
            executor.execute(delivery);
        } catch (RejectedExecutionException closing) {   // the last requests are still being answered: nothing is lost
            delivery.run();
        }
    }

    private static void failed(Subscription<?> s, Exception e) {
        LOG.log(System.Logger.Level.ERROR, (s.async() ? "async listener for " : "listener for ") + s.type().getName() + " failed", e);
    }

    /**
     * For modules: a way to tell the same module on the other servers something, if events are shared.
     *
     * @param name     one that nothing else uses, starting with {@code summer.}
     * @param received gets what the others sent, one after the other in the order each sent it. It should not take long: the next event waits
     */
    public Relay relay(String name, Consumer<String> received) {
        receive(name, received);
        return new Relay(name);
    }

    /** What {@link Events#relay} gives. */
    public final class Relay {
        private final String name;

        private Relay(String name) { this.name = name; }

        /** Whether there may be other servers that hear. */
        public boolean on() { return others != null; }

        /**
         * To the others, not to this server. In a transaction, once that has committed.
         *
         * @throws IllegalArgumentException if it is too long
         */
        public void send(String text) {
            SharedEvents to = others;
            if (to == null) return;
            SharedEvents.checked(name, text);
            CurrentTransaction tx = CurrentTransaction.get();
            if (tx == null) to.send(name, text);
            else tx.onCommit(() -> to.send(name, text));
        }
    }

    @Override public void measure(Metrics metrics) {
        SharedEvents to = others;
        if (to != null) to.measure(metrics);
    }

    void close() {
        SharedEvents from = others;
        if (from != null) from.stopReceiving();
        ExecutorService e = executor;
        if (e == null) return;
        e.shutdown();
        try {
            if (!e.awaitTermination(10, TimeUnit.SECONDS)) e.shutdownNow();
        } catch (InterruptedException ex) {
            e.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
