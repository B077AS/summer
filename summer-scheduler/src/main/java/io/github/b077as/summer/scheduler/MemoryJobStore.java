package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.When;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Jobs in memory: one instance, and a restart forgets them. */
@Component
@When(missing = JobStore.class)
public class MemoryJobStore implements JobStore {
    private record Id(String name, String key) { }

    private final Map<Id, JobRow> rows = new LinkedHashMap<>();

    public MemoryJobStore() { }

    @Override public Instant now() { return Instant.now(); }

    @Override public synchronized Optional<JobRow> read(String name, String key) { return Optional.ofNullable(rows.get(new Id(name, key))); }

    @Override public synchronized boolean insert(JobRow row) { return rows.putIfAbsent(new Id(row.name(), row.key()), row) == null; }

    @Override public synchronized boolean replace(JobRow row) {
        Id id = new Id(row.name(), row.key());
        JobRow stored = rows.get(id);
        if (stored == null || stored.version() != row.version()) return false;
        rows.put(id, versioned(row, row.version() + 1));
        return true;
    }

    @Override public synchronized boolean delete(JobRow row) {
        Id id = new Id(row.name(), row.key());
        JobRow stored = rows.get(id);
        if (stored == null || stored.version() != row.version()) return false;
        rows.remove(id);
        return true;
    }

    @Override public synchronized List<JobRow> controls(Collection<String> names) {
        List<JobRow> out = new ArrayList<>();
        for (String name : names) {
            JobRow row = rows.get(new Id(name, ""));
            if (row != null) out.add(row);
        }
        return out;
    }

    @Override public synchronized List<JobRow> due(Collection<String> names, Instant now, int limit) {
        Set<String> wanted = new HashSet<>(names);
        return rows.values().stream()
                .filter(r -> wanted.contains(r.name()) && r.due() != null && !r.due().isAfter(now) && r.free(now))
                .sorted(Comparator.comparing(JobRow::due)).limit(limit).toList();
    }

    @Override public synchronized Optional<Instant> nextDue(Collection<String> names, Instant now) {
        Set<String> wanted = new HashSet<>(names);
        return rows.values().stream().filter(r -> wanted.contains(r.name()) && r.due() != null)
                .map(r -> r.free(now) ? r.due() : r.leaseUntil()).filter(at -> at.isAfter(now)).min(Comparator.naturalOrder());
    }

    @Override public synchronized List<JobRow> rows(String name) { return rows.values().stream().filter(r -> r.name().equals(name)).toList(); }

    @Override public synchronized void rename(String from, String to) {
        if (!rows(to).isEmpty()) return;
        for (JobRow r : rows(from)) {
            rows.remove(new Id(from, r.key()));
            rows.put(new Id(to, r.key()), new JobRow(to, r.key(), r.due(), r.schedule(), r.data(), r.paused(), r.requested(), r.owner(),
                    r.leaseUntil(), r.version(), r.revision(), r.attempts(), r.lastError(), r.lastStart(), r.lastEnd()));
        }
    }

    private static JobRow versioned(JobRow r, long version) {
        return new JobRow(r.name(), r.key(), r.due(), r.schedule(), r.data(), r.paused(), r.requested(), r.owner(), r.leaseUntil(),
                version, r.revision(), r.attempts(), r.lastError(), r.lastStart(), r.lastEnd());
    }
}
