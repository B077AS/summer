package io.github.b077as.summer.scheduler;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.function.Function;

/**
 * {@code <schedule> [in Europe/Rome] [except italian-holidays,company-closed]}.
 *
 * @param zone   its own, or null for the scheduler's
 * @param except names of {@link DaysOff}
 * @param known  finds them, or null as long as the schedule was only read
 */
record Adjusted(Schedule base, ZoneId zone, List<String> except, Function<String, DaysOff> known) implements Schedule {
    private static final Duration SEARCHED = Duration.ofDays(3660);

    /** @throws IllegalArgumentException if one of the names is not known */
    static Schedule bound(Schedule schedule, Function<String, DaysOff> known) {
        if (!(schedule instanceof Adjusted a) || a.except.isEmpty()) return schedule;
        for (String name : a.except) {
            if (known.apply(name) == null) throw new IllegalArgumentException("'" + a + "': no days off are named " + name);
        }
        return new Adjusted(a.base, a.zone, a.except, known);
    }

    Schedule withoutDaysOff() { return new Adjusted(base, zone, List.of(), null); }

    @Override public Instant first(Instant now, ZoneId otherwise) {
        ZoneId z = zone == null ? otherwise : zone;
        return open(base.first(now, z), z, true);
    }

    @Override public Instant next(Instant due, Instant now, ZoneId otherwise) {
        ZoneId z = zone == null ? otherwise : zone;
        return open(base.next(due, now, z), z, false);
    }

    boolean off(Instant at, ZoneId otherwise) { return off(LocalDate.ofInstant(at, zone == null ? otherwise : zone)); }

    private boolean off(LocalDate day) {
        if (except.isEmpty()) return false;
        if (known == null) throw new IllegalStateException("'" + this + "': its days off are not known here");
        return except.stream().anyMatch(name -> known.apply(name).includes(day));
    }

    /** This time, or the first after it that is not on a day off. */
    private Instant open(Instant time, ZoneId z, boolean first) {
        Instant at = time;
        while (off(LocalDate.ofInstant(at, z))) {
            if (Duration.between(time, at).compareTo(SEARCHED) > 0) throw new IllegalStateException("'" + this + "': every day is off");
            Instant morning = LocalDate.ofInstant(at, z).plusDays(1).atStartOfDay(z).toInstant();
            // an interval that has yet to begin does so in the morning; one that has keeps its grid
            at = first && base instanceof Interval ? base.first(morning, z) : base.next(at, morning.minusNanos(1), z);
        }
        return at;
    }

    @Override public String toString() {
        return base + (zone == null ? "" : " in " + zone) + (except.isEmpty() ? "" : " except " + String.join(",", except));
    }
}
