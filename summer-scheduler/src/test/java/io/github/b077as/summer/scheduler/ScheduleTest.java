package io.github.b077as.summer.scheduler;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScheduleTest {
    /** Clocks jump 02:00 to 03:00 on 2027-03-28 and fall back 03:00 to 02:00 on 2027-10-31. */
    private static final ZoneId ROME = ZoneId.of("Europe/Rome");

    private static Instant at(String local) { return LocalDateTime.parse(local).atZone(ROME).toInstant(); }

    private static String local(Instant instant) {
        ZonedDateTime time = instant.atZone(ROME);
        return time.toLocalDateTime() + (time.getMonthValue() == 10 && time.getDayOfMonth() == 31 ? time.getOffset().toString() : "");
    }

    /** The first {@code count} runs of a job first registered at {@code start}, each finishing at once. */
    private static List<String> runs(String schedule, String start, int count) {
        Schedule s = Schedule.parse(schedule);
        List<String> runs = new ArrayList<>();
        Instant due = s.first(at(start), ROME);
        for (int i = 0; i < count; i++) {
            runs.add(local(due));
            due = s.next(due, due, ROME);
        }
        return runs;
    }

    @Test void intervalStartsAtOnceAndKeepsItsGrid() {
        assertEquals(List.of("2026-12-22T12:03", "2026-12-22T12:13", "2026-12-22T12:23"), runs("every 10m", "2026-12-22T12:03", 3));
        Schedule every = Schedule.parse("every 10m");
        // a run that took 25 minutes: the times it covered are skipped, the grid stays
        assertEquals(at("2026-12-22T12:30"), every.next(at("2026-12-22T12:00"), at("2026-12-22T12:25"), ROME));
        assertEquals(at("2026-12-22T12:30"), every.next(at("2026-12-22T12:00"), at("2026-12-22T12:20"), ROME));
    }

    @Test void intervalInsideHoursAndDays() {
        String office = "every 4h between 08:00-16:00 on mon,tue,wed,thu,fri";
        // 2026-12-25 is a Friday
        assertEquals(List.of("2026-12-25T08:00", "2026-12-25T12:00", "2026-12-25T16:00", "2026-12-28T08:00"),
                runs(office, "2026-12-25T07:00", 4));
        assertEquals(List.of("2026-12-25T09:30", "2026-12-25T12:00"), runs(office, "2026-12-25T09:30", 2), "at once when open");
        assertEquals(List.of("2026-12-28T08:00"), runs(office, "2026-12-26T09:00", 1), "Saturday");
        assertEquals(List.of("2026-12-22T23:00", "2026-12-23T02:00", "2026-12-23T22:00"),
                runs("every 4h between 22:00-02:00", "2026-12-22T23:00", 3), "across midnight");
        assertEquals(List.of("2026-12-28T00:00", "2026-12-28T12:00", "2027-01-04T00:00"), runs("every 12h on mon", "2026-12-27T10:00", 3));
    }

    @Test void calendar() {
        assertEquals(List.of("2026-12-23T03:00", "2026-12-24T03:00"), runs("daily 03:00", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-22T18:00", "2026-12-23T09:00"), runs("daily 18:00,9:00", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-28T09:00", "2027-01-04T09:00"), runs("weekly mon 09:00", "2026-12-22T12:00", 2));
        assertEquals(List.of("2027-01-01T00:00", "2027-02-01T00:00"), runs("monthly 1 00:00", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-31T23:00", "2027-01-31T23:00", "2027-02-28T23:00"), runs("monthly last 23:00", "2026-12-22T12:00", 3));
    }

    @Test void skippedAndRepeatedTimes() {
        assertEquals(List.of("2027-03-27T02:30", "2027-03-28T03:00", "2027-03-29T02:30"), runs("daily 02:30", "2027-03-26T12:00", 3));
        assertEquals(List.of("2027-03-28T03:00", "2027-03-29T02:15"), runs("daily 02:15,02:45", "2027-03-28T01:00", 2), "two skipped times are one run");
        assertEquals(List.of("2027-10-31T02:30+02:00", "2027-11-01T02:30"), runs("daily 02:30", "2027-10-31T00:00", 2));
        assertEquals(List.of("2027-03-28T03:00", "2027-03-29T02:30"), runs("cron 0 30 2 * * *", "2027-03-28T00:00", 2));
        assertEquals(List.of("2027-10-31T02:30+02:00", "2027-11-01T02:30"), runs("cron 0 30 2 * * *", "2027-10-31T00:00", 2));
        // an interval is elapsed time: it does not care what the clock shows
        assertEquals(List.of("2027-10-31T01:30+02:00", "2027-10-31T02:30+02:00", "2027-10-31T02:30+01:00", "2027-10-31T03:30+01:00"),
                runs("every 1h", "2027-10-31T01:30", 4));
    }

    @Test void cron() {
        assertEquals(List.of("2027-01-04T02:30", "2027-02-01T02:30"), runs("cron 0 30 2 ? * MON#1", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-25T00:00", "2027-01-29T00:00"), runs("cron 0 0 0 ? * FRIL", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-31T00:00", "2027-01-31T00:00"), runs("cron 0 0 0 L * ?", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-22T12:00:15", "2026-12-22T12:00:30"), runs("cron */15 * * * * *", "2026-12-22T12:00", 2));
        assertEquals(List.of("2026-12-27T08:00", "2027-01-03T08:00"), runs("cron 0 0 8 * * 0", "2026-12-22T12:00", 2), "0 is Sunday");
        assertEquals(List.of("2028-02-29T00:00", "2032-02-29T00:00"), runs("cron 0 0 0 29 FEB ?", "2026-12-22T12:00", 2));
        assertEquals(List.of("2027-08-13T00:00"), runs("cron 0 0 0 13 * FRI", "2027-01-01T00:00", 1), "day and weekday");
    }

    /** 01:00 UTC on 2027-03-28 and on 2027-10-31. */
    @Test void cronForEveryHourGoesByElapsedTime() {
        assertEquals(List.of("2027-10-31T02:30+02:00", "2027-10-31T02:45+02:00", "2027-10-31T02:00+01:00", "2027-10-31T02:15+01:00"),
                runs("cron 0 */15 * * * *", "2027-10-31T02:15", 4), "no silent hour");
        assertEquals(List.of("2027-10-31T02:00+02:00", "2027-10-31T02:00+01:00", "2027-10-31T03:00+01:00"), runs("cron 0 0 * * * *", "2027-10-31T01:30", 3));
        assertEquals(List.of("2027-03-28T01:41", "2027-03-28T03:41"), runs("cron 0 41 * * * *", "2027-03-28T01:00", 2), "02:41 does not exist");
        assertEquals(List.of("2027-03-28T03:00", "2027-03-28T04:00"), runs("cron 0 0 * * * *", "2027-03-28T01:30", 2));
    }

    @Test void cronForARareDay() {
        assertEquals(List.of("2044-02-29T00:00", "2072-02-29T00:00"), runs("cron 0 0 0 29 FEB MON", "2026-12-22T12:00", 2));
        assertEquals(List.of("2044-02-29T00:00"), runs("cron 0 0 0 ? FEB MON#5", "2026-12-22T12:00", 1));
        assertEquals(List.of("2044-02-29T00:00"), runs("cron 0 0 * 29 FEB MON", "2026-12-22T12:00", 1));
    }

    @Test void writtenFormIsCanonical() {
        for (String s : new String[] {"every 10m", "every 90s", "every 15m between 08:00-20:00 on mon,fri", "daily 03:00",
                "daily 09:00,18:00", "weekly mon 09:00", "monthly 1 00:00", "monthly last 23:00", "cron 0 30 2 ? * MON#1"}) {
            assertEquals(s, Schedule.parse(s).toString());
            assertEquals(Schedule.parse(s), Schedule.parse(Schedule.parse(s).toString()));
        }
        assertEquals("every 1h", Schedule.parse("Every  60m").toString());
        assertEquals("weekly mon,fri 09:00", Schedule.parse("weekly FRIDAY,monday 9:00").toString());
    }

    @Test void ownZoneAndDaysOff() {
        // 09:00 in New York is 15:00 in Rome, and 14:00 for the two weeks in which only New York has changed its clocks
        assertEquals(List.of("2027-03-13T15:00", "2027-03-14T14:00"), runs("daily 09:00 in America/New_York", "2027-03-13T12:00", 2));
        assertEquals("weekly mon,fri 09:00 in Europe/Rome except a-b,c", Schedule.parse("Weekly fri,mon 9:00 IN Europe/Rome Except A-B,c").toString());
        assertEquals("cron 0 0 9 * * * in UTC", Schedule.parse("cron 0 0 9 * * * in UTC").toString());
        assertThrows(IllegalStateException.class, () -> runs("daily 09:00 except c", "2027-03-13T12:00", 1), "nobody said which days");

        Set<String> off = Set.of("2026-12-25", "2026-12-26", "2027-01-01");
        assertEquals(List.of("2026-12-24T09:00", "2026-12-27T09:00", "2026-12-28T09:00"), without(off, "daily 09:00 except off", "2026-12-24T08:00", 3));
        assertEquals(List.of("2026-12-24T18:00", "2026-12-27T00:00", "2026-12-27T06:00"), without(off, "every 6h except off", "2026-12-24T18:00", 3), "the grid goes on");
        assertEquals(List.of("2026-12-27T00:00", "2026-12-27T07:00"), without(off, "every 7h except off", "2026-12-25T10:00", 2), "or begins when the days off end");
        assertEquals(List.of("2026-12-28T08:00", "2026-12-28T10:00"), without(off, "every 2h between 08:00-10:00 on mon,fri except off", "2026-12-25T07:00", 2));
        assertEquals(List.of("2027-02-01T00:00"), without(off, "monthly 1 00:00 except off", "2026-12-24T08:00", 1), "left out, not moved");
        assertEquals(List.of("2026-12-27T00:00"), without(off, "cron 0 0 0 * * * except off", "2026-12-24T08:00", 1));
    }

    private static List<String> without(Set<String> off, String schedule, String start, int count) {
        Schedule s = Adjusted.bound(Schedule.parse(schedule), name -> day -> off.contains(day.toString()));
        List<String> runs = new ArrayList<>();
        Instant due = s.first(at(start), ROME);
        for (int i = 0; i < count; i++) {
            runs.add(local(due));
            due = s.next(due, due, ROME);
        }
        return runs;
    }

    @Test void mistakesAreRefusedWithAReason() {
        for (String s : new String[] {"", "03:00", "every", "every 10", "every 0s", "every 500ms", "every 36501d", "every 106751991167d", "every 1d on mon",
                "every 1h between 08:00", "every 1h between 08:00-08:00", "every 1h until 5", "daily", "daily 24:00", "daily 03:00,",
                "weekly 09:00", "weekly funday 09:00", "monthly 0 00:00", "monthly 29 00:00", "monthly 1", "cron * * * * *",
                "cron 60 * * * * *", "cron 0 0 0 31 FEB ?", "cron 0 0 0 ? * MON-FRI#1", "daily 09:00 in", "daily 09:00 in Atlantis", "daily 09:00 except", "daily 09:00 except a,",
                "daily 09:00 except x in UTC", "in UTC", "except x", "cron 0 0 0 ? * FRI-MON", "cron 0 */0 * * * *"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> Schedule.parse(s), s);
            assertTrue(e.getMessage().length() > 10, s + ": " + e.getMessage());
        }
    }
}
