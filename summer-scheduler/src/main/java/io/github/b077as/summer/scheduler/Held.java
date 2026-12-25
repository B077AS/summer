package io.github.b077as.summer.scheduler;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * What a transaction has asked of a store that cannot take part in it: seen by the transaction, by nobody else, and never written.
 * Once it has committed, {@link Jobs} asks the real store the same again.
 */
final class Held implements JobStore {
    private record Place(String name, String key) { }

    private final JobStore real;
    /** What to ask the real one, in this order. */
    final List<Predicate<JobStore>> asked = new ArrayList<>();
    /** Empty for a row that is gone. */
    private final Map<Place, Optional<JobRow>> changed = new HashMap<>();

    Held(JobStore real) { this.real = real; }

    @Override public Instant now() { return real.now(); }

    @Override public Optional<JobRow> read(String name, String key) {
        Optional<JobRow> row = changed.get(new Place(name, key));
        return row != null ? row : real.read(name, key);
    }

    @Override public boolean insert(JobRow row) {
        if (read(row.name(), row.key()).isPresent()) return false;
        changed.put(new Place(row.name(), row.key()), Optional.of(row));
        return true;
    }

    @Override public boolean replace(JobRow row) { return change(row, Optional.of(row.next())); }

    @Override public boolean delete(JobRow row) { return change(row, Optional.empty()); }

    private boolean change(JobRow row, Optional<JobRow> to) {
        if (read(row.name(), row.key()).filter(stored -> stored.version() == row.version()).isEmpty()) return false;
        changed.put(new Place(row.name(), row.key()), to);
        return true;
    }

    @Override public List<JobRow> rows(String name) {
        Map<String, JobRow> all = new LinkedHashMap<>();
        for (JobRow row : real.rows(name)) all.put(row.key(), row);
        changed.forEach((place, row) -> {
            if (place.name().equals(name)) row.ifPresentOrElse(r -> all.put(place.key(), r), () -> all.remove(place.key()));
        });
        return new ArrayList<>(all.values());
    }

    @Override public List<JobRow> controls(Collection<String> names) { throw new UnsupportedOperationException(); }

    @Override public List<JobRow> due(Collection<String> names, Instant now, int limit) { throw new UnsupportedOperationException(); }

    @Override public Optional<Instant> nextDue(Collection<String> names, Instant now) { throw new UnsupportedOperationException(); }

    @Override public void rename(String from, String to) { throw new UnsupportedOperationException(); }
}
