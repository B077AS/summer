package io.github.b077as.summer.scheduler;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.List;
import java.util.Locale;

/**
 * {@code cron second minute hour day month weekday}: when both the day and the weekday are
 * restricted, both must match. Each field is a set of bits.
 *
 * @param lastDay      {@code L} in the day field
 * @param nth          {@code n} of {@code MON#n}, or 0
 * @param lastWeekday  {@code FRIL}: the last such day of the month
 * @param weekdays     bit 1 is Monday, bit 7 Sunday
 */
record CronSchedule(String text, long seconds, long minutes, long hours, long monthDays, boolean lastDay, long months,
                    long weekdays, int nth, boolean lastWeekday) implements Schedule {
    private static final List<String> MONTHS = List.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final List<String> WEEKDAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    /** Long enough for 29 February to fall on a given weekday, even across a century that has none. */
    private static final int DAYS_SEARCHED = 366 * 41;
    private static final long EVERY_HOUR = (1L << 24) - 1;

    static CronSchedule parse(String[] words) {
        String text = String.join(" ", words).substring(words[0].length()).strip();
        if (words.length != 7) {
            throw new IllegalArgumentException("'" + text + "' has " + (words.length - 1)
                    + " cron fields, not 6: second minute hour day month weekday");
        }
        long seconds = field(words[1], 0, 59, null);
        long minutes = field(words[2], 0, 59, null);
        long hours = field(words[3], 0, 23, null);
        String day = words[4];
        boolean lastDay = day.equalsIgnoreCase("L");
        long monthDays = lastDay ? 0 : field(day.equals("?") ? "*" : day, 1, 31, null);
        long months = field(words[5], 1, 12, MONTHS);
        String week = words[6].equals("?") ? "*" : words[6].toUpperCase(Locale.ROOT);
        int nth = 0;
        boolean lastWeekday = false;
        int hash = week.indexOf('#');
        if (hash >= 0) {
            nth = number(week.substring(hash + 1), 1, 5, null);
            week = single(week.substring(0, hash));
        } else if (week.length() > 1 && week.endsWith("L")) {
            lastWeekday = true;
            week = single(week.substring(0, week.length() - 1));
        }
        long weekdays = field(week, 0, 7, WEEKDAYS);
        weekdays = (weekdays | (weekdays & 1) << 7) & ~1L;   // 0 and 7 are both Sunday
        CronSchedule cron = new CronSchedule(text, seconds, minutes, hours, monthDays, lastDay, months, weekdays, nth, lastWeekday);
        LocalDate date = LocalDate.of(2000, 1, 1);
        for (int i = 0; i < DAYS_SEARCHED; i++, date = date.plusDays(1)) {
            if (cron.matches(date)) return cron;
        }
        throw new IllegalArgumentException("'" + text + "' never happens");
    }

    private static String single(String text) {
        if (text.equals("*") || text.contains(",") || text.contains("-") || text.contains("/")) {
            throw new IllegalArgumentException("'" + text + "': # and L take one weekday");
        }
        return text;
    }

    private static int number(String text, int min, int max, List<String> names) {
        if (names != null) {
            int named = names.indexOf(text.toUpperCase(Locale.ROOT));
            if (named >= 0) return named + 1;
        }
        if (text.matches("\\d{1,2}")) {
            int n = Integer.parseInt(text);
            if (n >= min && n <= max) return n;
        }
        throw new IllegalArgumentException("'" + text + "' is not between " + min + " and " + max);
    }

    private static long field(String text, int min, int max, List<String> names) {
        long bits = 0;
        for (String part : text.split(",", -1)) {
            int slash = part.indexOf('/');
            int step = slash < 0 ? 1 : number(part.substring(slash + 1), 1, max, null);
            String range = slash < 0 ? part : part.substring(0, slash);
            int from;
            int to;
            if (range.equals("*")) {
                from = min;
                to = max;
            } else {
                int dash = range.indexOf('-');
                from = number(dash < 0 ? range : range.substring(0, dash), min, max, names);
                to = dash >= 0 ? number(range.substring(dash + 1), min, max, names) : slash < 0 ? from : max;
                // MON-SUN: Sunday is the end of the week, not its start
                if (to < from) throw new IllegalArgumentException("'" + range + "' goes backwards");
            }
            for (int i = from; i <= to; i += step) bits |= 1L << i;
        }
        return bits;
    }

    private static boolean has(long bits, int value) { return (bits & 1L << value) != 0; }

    private boolean matches(LocalDate date) {
        int day = date.getDayOfMonth();
        if (!has(months, date.getMonthValue()) || !has(weekdays, date.getDayOfWeek().getValue())) return false;
        if (nth != 0 && (day - 1) / 7 + 1 != nth) return false;
        if (lastWeekday && day + 7 <= date.lengthOfMonth()) return false;
        return lastDay ? day == date.lengthOfMonth() : has(monthDays, day);
    }

    @Override public Instant first(Instant now, ZoneId zone) { return after(now, zone); }

    @Override public Instant next(Instant due, Instant now, ZoneId zone) { return after(due.isAfter(now) ? due : now, zone); }

    /**
     * A schedule for certain hours goes by what the clock shows. One for every hour means "every so many minutes", so it goes
     * by elapsed time: it neither falls silent in the hour that comes twice nor runs for the one that is skipped.
     */
    private Instant after(Instant after, ZoneId zone) {
        if (hours != EVERY_HOUR) return search(after, zone);
        Instant start = after;   // the zone's offset is the same from here to the next change
        Instant from = after;
        while (true) {
            ZoneOffsetTransition change = zone.getRules().nextTransition(start);
            Instant at = search(from, zone.getRules().getOffset(start));
            if (change == null || at.isBefore(change.getInstant())) return at;
            start = change.getInstant();
            from = start.minusNanos(1);   // the moment of the change itself counts
        }
    }

    private Instant search(Instant after, ZoneId zone) {
        LocalDate today = LocalDate.ofInstant(after, zone);
        // times of day this long before "now" cannot be in the future, whatever a clock change does
        int earliest = LocalTime.ofInstant(after, zone).toSecondOfDay() - 2 * 3600;
        LocalDate date = today.minusDays(1);
        for (int i = 0; i < DAYS_SEARCHED; i++, date = date.plusDays(1)) {
            if (!matches(date)) continue;
            int floor = date.equals(today) ? earliest : 0;
            for (int h = 0; h < 24; h++) {
                if (!has(hours, h) || h * 3600 + 3599 < floor) continue;
                for (int m = 0; m < 60; m++) {
                    if (!has(minutes, m) || h * 3600 + m * 60 + 59 < floor) continue;
                    for (int s = 0; s < 60; s++) {
                        if (!has(seconds, s)) continue;
                        Instant at = Schedule.instant(date, LocalTime.of(h, m, s), zone);
                        if (at.isAfter(after)) return at;
                    }
                }
            }
        }
        throw new IllegalStateException("no next time for '" + this + "'");
    }

    @Override public String toString() { return "cron " + text; }
}
