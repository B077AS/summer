package io.github.b077as.summer.core;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The lifetime of {@link PerRequest} components. Whoever handles a request wraps it in {@link #run}; the binding is a
 * {@link ScopedValue}, so it is visible to the calling thread and to structured-concurrency child tasks, and nowhere else.
 */
public final class RequestScope {
    private static final ScopedValue<Store> CURRENT = ScopedValue.newInstance();

    private RequestScope() { }

    public static boolean isActive() { return CURRENT.isBound(); }

    /** Runs the task in a new scope and closes the scope's components afterwards, newest first. */
    public static void run(Task task) throws Exception {
        Store store = new Store();
        Throwable failure = null;
        try {
            ScopedValue.where(CURRENT, store).<Void, Exception>call(() -> {
                task.run();
                return null;
            });
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            store.close(failure);
        }
    }

    static <T> T get(Object key, Supplier<T> factory, Consumer<T> onClose) {
        if (!CURRENT.isBound()) throw new IllegalStateException("a @PerRequest component was used outside a request scope");
        Caches.refuse("a @PerRequest component was used");
        return CURRENT.get().get(key, factory, onClose);
    }

    private static final class Store {
        private final ReentrantLock lock = new ReentrantLock();
        private Map<Object, Object> components;
        private List<Runnable> closers;
        private boolean closed;

        @SuppressWarnings("unchecked")
        <T> T get(Object key, Supplier<T> factory, Consumer<T> onClose) {
            lock.lock();
            try {
                if (closed) throw new IllegalStateException("the request scope has already ended");
                if (components == null) {
                    components = new IdentityHashMap<>(4);
                    closers = new ArrayList<>(4);
                }
                Object existing = components.get(key);
                if (existing != null) return (T) existing;
                T created = factory.get();
                components.put(key, created);
                if (onClose != null) closers.add(() -> onClose.accept(created));
                return created;
            } finally {
                lock.unlock();
            }
        }

        void close(Throwable failure) {
            lock.lock();
            try {
                closed = true;
                for (int i = closers == null ? -1 : closers.size() - 1; i >= 0; i--) {
                    try {
                        closers.get(i).run();
                    } catch (RuntimeException | Error e) {
                        if (failure != null) failure.addSuppressed(e);
                        else System.getLogger(RequestScope.class.getName()).log(System.Logger.Level.WARNING, "closing a request component failed", e);
                    }
                }
            } finally {
                lock.unlock();
            }
        }
    }
}
