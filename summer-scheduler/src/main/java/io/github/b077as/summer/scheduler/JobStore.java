package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.CurrentTransaction;

import java.sql.Connection;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Where jobs are kept. All that happens to a job is decided by {@link Jobs}; a store only reads rows and writes them on
 * condition that nobody else has, which is all a cluster needs.
 */
public interface JobStore {

    /**
     * This store writing through a connection the caller holds, so that the writes are part of its transaction.
     *
     * @throws UnsupportedOperationException if this store is not a database
     */
    default JobStore on(Connection connection) {
        throw new UnsupportedOperationException("to join a transaction the jobs must be in the database: add @Use(JdbcSchedule.class)");
    }

    /**
     * This store for what the application asks for, as against the scheduler's own work: writing through the transaction the
     * application is in, or outside one if {@code tx} is null. A store that cannot take part gives null for a transaction; then
     * what was asked for is done once that has committed.
     *
     * @param writes false to read only, which locks nothing
     */
    default JobStore here(CurrentTransaction tx, boolean writes) { return tx == null ? this : null; }

    /** The one clock all instances go by. */
    Instant now();

    Optional<JobRow> read(String name, String key);

    /** False if there is such a row already. */
    boolean insert(JobRow row);

    /** Writes the row if the stored one still has {@code row.version()}, and raises the version. */
    boolean replace(JobRow row);

    /**
     * {@link #replace} for each of these rows, all different; says which were written. Unlike {@code replace} it does not wait for
     * somebody else's transaction: a row that one holds counts as not written.
     */
    default boolean[] replaceAll(List<JobRow> rows) {
        boolean[] written = new boolean[rows.size()];
        for (int i = 0; i < written.length; i++) written[i] = replace(rows.get(i));
        return written;
    }

    /** Deletes the row if it still has {@code row.version()}. */
    boolean delete(JobRow row);

    /** The rows with an empty key of these jobs. */
    List<JobRow> controls(Collection<String> names);

    /** Rows of these jobs that are due and {@link JobRow#free free}, earliest first. */
    List<JobRow> due(Collection<String> names, Instant now, int limit);

    /**
     * {@link #due} without the rows that somebody else's open transaction holds, as far as the store can tell. Asked only after such
     * rows were in the way, so it may cost more.
     */
    default List<JobRow> dueUnlocked(Collection<String> names, Instant now, int limit) { return due(names, now, limit); }

    /** The first moment after {@code now} at which something becomes due or a lease runs out. */
    Optional<Instant> nextDue(Collection<String> names, Instant now);

    List<JobRow> rows(String name);

    /** Moves every row of one name to another, unless the new name has rows. */
    void rename(String from, String to);
}
