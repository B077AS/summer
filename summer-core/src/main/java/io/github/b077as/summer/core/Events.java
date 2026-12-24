package io.github.b077as.summer.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Typed in-process events. {@link #publish} calls every {@link On} method whose parameter type matches, in {@link Order}.
 * Synchronous listeners run on the publishing thread and their failures reach the publisher.
 */
public final class Events {
    private static final System.Logger LOG = System.getLogger(Events.class.getName());

    private record Subscription<E>(Class<E> type, int order, boolean async, Container.Listener<E> listener) {
        void deliver(Object event) throws Exception { listener.on(type.cast(event)); }
    }

    private final List<Subscription<?>> subscriptions = new CopyOnWriteArrayList<>();
    private volatile ExecutorService executor;
    private volatile boolean open;

    Events() { }

    <E> void subscribe(Class<E> type, int order, boolean async, Container.Listener<E> listener) {
        int at = 0;
        while (at < subscriptions.size() && subscriptions.get(at).order() <= order) at++;
        subscriptions.add(at, new Subscription<>(type, order, async, listener));
        if (async && executor == null) executor = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("summer-event-", 0).factory());
    }

    void open() { open = true; }

    public void publish(Object event) {
        if (event == null) throw new NullPointerException("event");
        if (!open) throw new IllegalStateException("events can be published from @Start onwards, not while components are being built");
        for (Subscription<?> s : subscriptions) {
            if (!s.type().isInstance(event)) continue;
            if (s.async()) {
                Runnable delivery = () -> {
                    try {
                        s.deliver(event);
                    } catch (Exception e) {
                        LOG.log(System.Logger.Level.ERROR, "async listener for " + s.type().getName() + " failed", e);
                    }
                };
                try {
                    executor.execute(delivery);
                } catch (RejectedExecutionException closing) {   // the last requests are still being answered: nothing is lost
                    delivery.run();
                }
            } else {
                try {
                    s.deliver(event);
                } catch (RuntimeException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException("listener for " + s.type().getName() + " failed", e);
                }
            }
        }
    }

    void close() {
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
