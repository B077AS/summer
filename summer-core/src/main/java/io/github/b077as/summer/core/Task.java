package io.github.b077as.summer.core;

/** A piece of work that may throw. */
@FunctionalInterface
public interface Task {
    void run() throws Exception;
}
