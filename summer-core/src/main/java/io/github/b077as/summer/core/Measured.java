package io.github.b077as.summer.core;

/** A component that has numbers to show. It is asked once, at the start, if the application uses {@code summer-monitor}. */
public interface Measured {
    void measure(Metrics metrics);
}
