package io.github.b077as.summer.scheduler;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Set;

/**
 * {@code every 10m [between 08:00-20:00] [on mon,tue]}. Without hours and days the grid is in elapsed time from the first
 * run. With them it starts afresh each day at the opening time.
 *
 * @param from null, with {@code to}, for the whole day
 */
record Interval(Duration every, LocalTime from, LocalTime to, Set<DayOfWeek> days) implements Schedule {

    /** A hundred years. Far longer ones pass what a database, or an {@link Instant} in milliseconds, can hold. */
    private static final Duration LONGEST = Duration.ofDays(36_500);

    static Interval parse(String[] words) {
        String example = "'" + String.join(" ", words) + "' should look like 'every 15m between 08:00-20:00 on mon,fri'";
        if (words.length < 2) throw new IllegalArgumentException(example);
        Duration every = Words.duration(words[1]);
        if (every.compareTo(Duration.ofSeconds(1)) < 0) throw new IllegalArgumentException("'" + words[1] + "': the shortest interval is 1s");
        if (every.compareTo(LONGEST) > 0) throw new IllegalArgumentException("'" + words[1] + "': the longest interval is " + LONGEST.toDays() + "d");
        LocalTime from = null;
        LocalTime to = null;
        Set<DayOfWeek> days = EnumSet.allOf(DayOfWeek.class);
        int i = 2;
        if (i + 1 < words.length && words[i].equalsIgnoreCase("between")) {
            String[] hours = words[i + 1].split("-", -1);
            if (hours.length != 2) throw new IllegalArgumentException("'" + words[i + 1] + "' should look like 08:00-20:00");
            from = Words.time(hours[0]);
            to = Words.time(hours[1]);
            if (from.equals(to)) throw new IllegalArgumentException("'" + words[i + 1] + "' opens and closes at the same time");
            i += 2;
        }
        if (i + 1 < words.length && words[i].equalsIgnoreCase("on")) {
            days = Words.days(words[i + 1]);
            i += 2;
        }
        if (i != words.length) throw new IllegalArgumentException(example);
        Interval interval = new Interval(every, from, to, days);
        if (interval.restricted() && every.compareTo(Duration.ofDays(1)) >= 0) {
            throw new IllegalArgumentException("hours and days limit an interval shorter than a day: use daily or weekly for " + words[1]);
        }
        return interval;
    }

    private boolean restricted() { return from != null || days.size() < 7; }

    @Override public Instant first(Instant now, ZoneId zone) {
        // at once if now is inside the hours: the slot search looks strictly after the given instant
        return !restricted() || open(now, zone) ? now : slot(now, zone);
    }

    @Override public Instant next(Instant due, Instant now, ZoneId zone) {
        Instant after = due.isAfter(now) ? due : now;
        if (restricted()) return slot(after, zone);
        long passed = Duration.between(due, after).dividedBy(every);
        return due.plus(every.multipliedBy(passed + 1));
    }

    private Instant opens(LocalDate date, ZoneId zone) {
        return Schedule.instant(date, from == null ? LocalTime.MIDNIGHT : from, zone);
    }

    /** The last instant of the window that opens on this date. */
    private Instant closes(LocalDate date, ZoneId zone) {
        if (from == null) return Schedule.instant(date.plusDays(1), LocalTime.MIDNIGHT, zone).minusNanos(1);
        return Schedule.instant(to.isAfter(from) ? date : date.plusDays(1), to, zone);
    }

    private boolean open(Instant at, ZoneId zone) {
        LocalDate today = LocalDate.ofInstant(at, zone);
        for (LocalDate date : new LocalDate[] {today.minusDays(1), today}) {
            if (days.contains(date.getDayOfWeek()) && !at.isBefore(opens(date, zone)) && !at.isAfter(closes(date, zone))) return true;
        }
        return false;
    }

    /** The first grid point strictly after {@code after}. */
    private Instant slot(Instant after, ZoneId zone) {
        LocalDate date = LocalDate.ofInstant(after, zone).minusDays(1);
        for (int i = 0; i < 10; i++, date = date.plusDays(1)) {
            if (!days.contains(date.getDayOfWeek())) continue;
            Instant opens = opens(date, zone);
            if (after.isBefore(opens)) return opens;
            Instant slot = opens.plus(every.multipliedBy(Duration.between(opens, after).dividedBy(every) + 1));
            if (!slot.isAfter(closes(date, zone))) return slot;
        }
        throw new IllegalStateException("no next time for '" + this + "'");
    }

    @Override public String toString() {
        StringBuilder out = new StringBuilder("every ").append(written(every));
        if (from != null) out.append(" between ").append(from).append('-').append(to);
        if (days.size() < 7) out.append(" on ").append(Words.days(days));
        return out.toString();
    }

    private static String written(Duration d) {
        long millis = d.toMillis();
        if (millis % 86_400_000 == 0) return millis / 86_400_000 + "d";
        if (millis % 3_600_000 == 0) return millis / 3_600_000 + "h";
        if (millis % 60_000 == 0) return millis / 60_000 + "m";
        if (millis % 1000 == 0) return millis / 1000 + "s";
        return millis + "ms";
    }
}
