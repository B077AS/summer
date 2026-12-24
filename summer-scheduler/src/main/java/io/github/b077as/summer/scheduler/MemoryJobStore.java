package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.Function;

/** Jobs in memory: one instance, and a restart forgets them. */
@Component
@When(missing = JobStore.class)
public class MemoryJobStore implements JobStore {

    /** The rows of one job, those that wait in the order in which they become due: a long backlog is not searched. */
    private static final class Shelf {
        final Map<String, JobRow> rows = new LinkedHashMap<>();
        final TreeSet<JobRow> waiting = new TreeSet<>(by(JobRow::due));
        final TreeSet<JobRow> held = new TreeSet<>(by(JobRow::leaseUntil));

        private static Comparator<JobRow> by(Function<JobRow, Instant> time) { return Comparator.comparing(time).thenComparing(JobRow::key); }

        void put(JobRow row) {
            remove(row.key());
            rows.put(row.key(), row);
            if (row.due() != null) (row.owner() == null ? waiting : held).add(row);
        }

        JobRow remove(String key) {
            JobRow old = rows.get(key);
            if (old == null) return null;
            if (old.due() != null) (old.owner() == null ? waiting : held).remove(old);
            return rows.remove(key);
        }
    }

    private final Map<String, Shelf> shelves = new HashMap<>();

    public MemoryJobStore() { }

    /** In milliseconds, like a database's: a job behaves the same on both. */
    @Override public Instant now() { return Instant.now().truncatedTo(ChronoUnit.MILLIS); }

    @Override public synchronized Optional<JobRow> read(String name, String key) {
        Shelf shelf = shelves.get(name);
        return shelf == null ? Optional.empty() : Optional.ofNullable(shelf.rows.get(key));
    }

    @Override public synchronized boolean insert(JobRow row) {
        Shelf shelf = shelves.computeIfAbsent(row.name(), n -> new Shelf());
        if (shelf.rows.containsKey(row.key())) return false;
        shelf.put(row);
        return true;
    }

    @Override public synchronized boolean replace(JobRow row) {
        if (!current(row)) return false;
        shelves.get(row.name()).put(row.next());
        return true;
    }

    @Override public synchronized boolean delete(JobRow row) {
        if (!current(row)) return false;
        shelves.get(row.name()).remove(row.key());
        return true;
    }

    private boolean current(JobRow row) { return read(row.name(), row.key()).map(stored -> stored.version() == row.version()).orElse(false); }

    @Override public synchronized List<JobRow> controls(Collection<String> names) {
        List<JobRow> out = new ArrayList<>();
        for (String name : names) read(name, "").ifPresent(out::add);
        return out;
    }

    @Override public synchronized List<JobRow> due(Collection<String> names, Instant now, int limit) {
        List<JobRow> out = new ArrayList<>();
        for (String name : names) {
            Shelf shelf = shelves.get(name);
            if (shelf == null) continue;
            int left = limit;
            for (JobRow row : shelf.waiting) {
                if (left-- == 0 || row.due().isAfter(now)) break;
                out.add(row);
            }
            for (JobRow row : shelf.held) {
                if (!row.free(now)) break;
                if (!row.due().isAfter(now)) out.add(row);
            }
        }
        out.sort(Comparator.comparing(JobRow::due));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    @Override public synchronized Optional<Instant> nextDue(Collection<String> names, Instant now) {
        Instant first = null;
        for (String name : names) {
            Shelf shelf = shelves.get(name);
            if (shelf == null) continue;
            // the empty key sorts first among equal times, so this finds the first row due after now
            JobRow row = shelf.waiting.ceiling(JobRow.at(name, now.plusNanos(1)));
            if (row != null) first = earlier(first, row.due());
            for (JobRow held : shelf.held) {
                if (!held.free(now)) {
                    first = earlier(first, held.leaseUntil());
                    break;
                }
                if (held.due().isAfter(now)) first = earlier(first, held.due());
            }
        }
        return Optional.ofNullable(first);
    }

    private static Instant earlier(Instant a, Instant b) { return a == null || b.isBefore(a) ? b : a; }

    @Override public synchronized List<JobRow> rows(String name) {
        Shelf shelf = shelves.get(name);
        return shelf == null ? List.of() : new ArrayList<>(shelf.rows.values());
    }

    @Override public synchronized void rename(String from, String to) {
        if (!rows(to).isEmpty()) return;
        Shelf old = shelves.remove(from);
        if (old == null) return;
        Shelf shelf = new Shelf();
        for (JobRow row : old.rows.values()) shelf.put(row.named(to));
        shelves.put(to, shelf);
    }
}
