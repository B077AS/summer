package io.github.b077as.summer.core;

/** Deferred access to a component: needed for {@link PerRequest} components, useful for lazy ones. */
@FunctionalInterface
public interface Provider<T> {
    T get();
}
