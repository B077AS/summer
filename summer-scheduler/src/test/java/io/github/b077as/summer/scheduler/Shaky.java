package io.github.b077as.summer.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/** A store whose clock can jump and which can stop answering, as a database does. */
final class Shaky implements JobStore {
    private final JobStore real;
    volatile Duration shift = Duration.ZERO;
    /** What every call throws, or null while the store works. */
    volatile Supplier<Throwable> broken;

    Shaky(JobStore real) { this.real = real; }

    @SuppressWarnings("unchecked")
    static <T extends Throwable> void sneak(Throwable t) throws T { throw (T) t; }

    private JobStore real() {
        Supplier<Throwable> now = broken;
        if (now != null) Shaky.<RuntimeException>sneak(now.get());
        return real;
    }

    @Override public Instant now() { return real().now().plus(shift); }
    @Override public Optional<JobRow> read(String name, String key) { return real().read(name, key); }
    @Override public boolean insert(JobRow row) { return real().insert(row); }
    @Override public boolean replace(JobRow row) { return real().replace(row); }
    @Override public boolean delete(JobRow row) { return real().delete(row); }
    @Override public List<JobRow> controls(Collection<String> names) { return real().controls(names); }
    @Override public List<JobRow> due(Collection<String> names, Instant now, int limit) { return real().due(names, now, limit); }
    @Override public Optional<Instant> nextDue(Collection<String> names, Instant now) { return real().nextDue(names, now); }
    @Override public List<JobRow> rows(String name) { return real().rows(name); }
    @Override public void rename(String from, String to) { real().rename(from, to); }
}
