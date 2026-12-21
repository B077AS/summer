package io.github.b077as.summer.core;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** A singleton created on first use. */
final class Lazy<T> implements Provider<T> {
    private final ReentrantLock lock = new ReentrantLock();
    private final Supplier<T> factory;
    private volatile T value;
    private boolean creating;

    Lazy(Supplier<T> factory) { this.factory = factory; }

    @Override public T get() {
        T v = value;
        if (v != null) return v;
        lock.lock();
        try {
            if (value == null) {
                if (creating) throw new WiringException("a lazy component asked for itself while it was being created");
                creating = true;
                try {
                    value = factory.get();
                } finally {
                    creating = false;
                }
            }
            return value;
        } finally {
            lock.unlock();
        }
    }
}
