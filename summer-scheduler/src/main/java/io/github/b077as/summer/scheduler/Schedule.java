package io.github.b077as.summer.scheduler;

import io.github.b077as.summer.core.Converters;

import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;

/**
 * When a repeating job runs. It has a written form, which configuration and the database use:
 * <pre>
 * every 10m
 * every 15m between 08:00-20:00 on mon,tue,wed,thu,fri
 * daily 03:00                      daily 09:00,18:00
 * weekly mon 09:00
 * monthly 1 00:00                  monthly last 23:00
 * cron 0 30 2 ? * MON#1
 * </pre>
 * Each may end with a time zone of its own, and with {@link DaysOff} to leave out:
 * <pre>
 * daily 09:00 in America/New_York
 * weekly mon,fri 09:00 in Europe/Rome except italian-holidays,company-closed
 * </pre>
 * {@link #parse} reads it and {@code toString} writes it back in one canonical spelling.
 * <p>
 * Calendar times are wall-clock times in a zone. A time that a clock change skips runs at the moment of the change; a time it
 * repeats runs the first time only. Intervals, and cron for every hour, go by elapsed time instead.
 */
public sealed interface Schedule permits Interval, Calendar, CronSchedule, Adjusted {

    /** When a job that has never run is first due. */
    Instant first(Instant now, ZoneId zone);

    /**
     * The next due time after the run that was due at {@code due}. It is after {@code now} too: times that passed in between
     * are not made up one by one.
     */
    Instant next(Instant due, Instant now, ZoneId zone);

    /** @throws IllegalArgumentException with a message saying what is wrong */
    static Schedule parse(String text) {
        String[] words = text.strip().split("\\s+");
        ZoneId zone = null;
        List<String> except = List.of();
        for (int left = words.length - 2; left > 0; left -= 2) {
            if (words[left].equalsIgnoreCase("except") && except.isEmpty() && zone == null) except = Words.names(words[left + 1]);
            else if (words[left].equalsIgnoreCase("in") && zone == null) zone = Words.zone(words[left + 1]);
            else break;
            words = Arrays.copyOf(words, left);
        }
        Schedule base = parse(words, text);
        return zone == null && except.isEmpty() ? base : new Adjusted(base, zone, except, null);
    }

    private static Schedule parse(String[] words, String text) {
        return switch (words[0].toLowerCase(Locale.ROOT)) {
            case "every" -> Interval.parse(words);
            case "daily" -> {
                Words.expect(words, 2, "daily 03:00");
                yield new Calendar(EnumSet.allOf(DayOfWeek.class), 0, Words.times(words[1]));
            }
            case "weekly" -> {
                Words.expect(words, 3, "weekly mon 09:00");
                yield new Calendar(Words.days(words[1]), 0, Words.times(words[2]));
            }
            case "monthly" -> {
                Words.expect(words, 3, "monthly 1 00:00");
                yield new Calendar(Set.of(), Words.dayOfMonth(words[1]), Words.times(words[2]));
            }
            case "cron" -> CronSchedule.parse(words);
            default -> throw new IllegalArgumentException("'" + text + "' is not a schedule: it starts with every, daily, weekly, monthly or cron");
        };
    }

    /** The instant at which clocks in the zone show this date and time, or jump over it. */
    static Instant instant(LocalDate date, LocalTime time, ZoneId zone) {
        LocalDateTime local = LocalDateTime.of(date, time);
        ZoneOffsetTransition change = zone.getRules().getTransition(local);
        if (change != null && change.isGap()) return change.getInstant();
        return local.atZone(zone).toInstant();   // a repeated time: the earlier of the two
    }

    /** The parts of the written form. */
    final class Words {
        private Words() { }

        static void expect(String[] words, int count, String example) {
            if (words.length != count) throw new IllegalArgumentException("'" + String.join(" ", words) + "' should look like '" + example + "'");
        }

        static ZoneId zone(String text) {
            try {
                return ZoneId.of(text);
            } catch (DateTimeException e) {
                throw new IllegalArgumentException("'" + text + "' is not a time zone: write one like Europe/Rome");
            }
        }

        static List<String> names(String text) {
            List<String> names = List.of(text.toLowerCase(Locale.ROOT).split(",", -1));
            for (String name : names) {
                if (!name.matches("[a-z0-9][a-z0-9-]*")) throw new IllegalArgumentException("'" + name + "' cannot name days off: letters, digits and -");
            }
            return names;
        }

        static LocalTime time(String text) {
            try {
                return LocalTime.parse(text.indexOf(':') == 1 ? "0" + text : text);
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("'" + text + "' is not a time: write HH:mm, from 00:00 to 23:59");
            }
        }

        static List<LocalTime> times(String text) {
            TreeSet<LocalTime> times = new TreeSet<>();
            for (String one : text.split(",", -1)) times.add(time(one));
            return new ArrayList<>(times);
        }

        static Set<DayOfWeek> days(String text) {
            EnumSet<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
            for (String one : text.split(",", -1)) days.add(day(one));
            return days;
        }

        private static DayOfWeek day(String text) {
            String wanted = text.toUpperCase(Locale.ROOT);
            for (DayOfWeek d : DayOfWeek.values()) {
                if (d.name().equals(wanted) || d.name().substring(0, 3).equals(wanted)) return d;
            }
            throw new IllegalArgumentException("'" + text + "' is not a day: write mon, tue, wed, thu, fri, sat or sun");
        }

        static int dayOfMonth(String text) {
            if (text.equalsIgnoreCase("last")) return Monthly.LAST;
            int day = text.matches("\\d{1,2}") ? Integer.parseInt(text) : 0;
            if (day < 1 || day > 28) {
                throw new IllegalArgumentException("'" + text + "' is not a day of every month: write 1 to 28, or last");
            }
            return day;
        }

        static Duration duration(String text) {
            try {
                return Converters.DURATION.parse().apply(text);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("'" + text + "' is not " + Converters.DURATION.expected());
            }
        }

        static String days(Set<DayOfWeek> days) {
            StringBuilder out = new StringBuilder();
            for (DayOfWeek d : DayOfWeek.values()) {
                if (days.contains(d)) out.append(out.isEmpty() ? "" : ",").append(d.name().substring(0, 3).toLowerCase(Locale.ROOT));
            }
            return out.toString();
        }
    }
}
