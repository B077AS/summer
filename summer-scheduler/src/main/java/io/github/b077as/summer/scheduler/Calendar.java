package io.github.b077as.summer.scheduler;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/**
 * {@code daily}, {@code weekly} and {@code monthly}.
 *
 * @param days       the days of the week, empty for a monthly schedule
 * @param dayOfMonth 0 for daily and weekly, {@link Monthly#LAST} for the last day
 * @param times      sorted
 */
record Calendar(Set<DayOfWeek> days, int dayOfMonth, List<LocalTime> times) implements Schedule {

    @Override public Instant first(Instant now, ZoneId zone) { return after(now, zone); }

    @Override public Instant next(Instant due, Instant now, ZoneId zone) { return after(due.isAfter(now) ? due : now, zone); }

    private boolean matches(LocalDate date) {
        if (dayOfMonth == 0) return days.contains(date.getDayOfWeek());
        return date.getDayOfMonth() == (dayOfMonth == Monthly.LAST ? date.lengthOfMonth() : dayOfMonth);
    }

    private Instant after(Instant after, ZoneId zone) {
        LocalDate date = LocalDate.ofInstant(after, zone).minusDays(1);
        for (int i = 0; i < 70; i++, date = date.plusDays(1)) {
            if (!matches(date)) continue;
            for (LocalTime time : times) {
                Instant at = Schedule.instant(date, time, zone);
                if (at.isAfter(after)) return at;
            }
        }
        throw new IllegalStateException("no next time for '" + this + "'");
    }

    @Override public String toString() {
        StringJoiner at = new StringJoiner(",");
        for (LocalTime time : times) at.add(time.toString());
        if (dayOfMonth != 0) return "monthly " + (dayOfMonth == Monthly.LAST ? "last" : dayOfMonth) + " " + at;
        return days.size() == 7 ? "daily " + at : "weekly " + Words.days(days) + " " + at;
    }
}
