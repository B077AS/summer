package io.github.b077as.summer.core;

/** For modules, not for applications: something that has others of its kind by name, as {@code summer-data}'s pool has {@code db.pools.*}. */
public interface Named<T> {

    /** @throws IllegalArgumentException if there is none, with a message that says which setting makes one */
    T named(String name);
}
