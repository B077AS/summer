package io.github.b077as.summer.data;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.core.PageRequest;

import java.util.List;
import java.util.Optional;

/**
 * The rows of one table. Declare {@code interface Users extends Repo<User, UUID>}, add {@link Query} methods, and take it
 * as a constructor parameter: the class behind it is written at build time.
 */
public interface Repo<T, K> {
    /**
     * Inserts or updates, and returns what was saved: for a record, a new one with its key and times filled in. A row with a
     * {@link Version} that was changed or deleted since it was read is a {@link DataException.Conflict}.
     */
    T save(T row);

    Optional<T> find(K key);

    List<T> all();

    /** By key order. */
    Page<T> all(PageRequest page);

    /** False if there was no such row. */
    boolean delete(K key);

    long count();
}
