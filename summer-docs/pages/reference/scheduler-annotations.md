---
title: Scheduler annotations
group: Reference
position: 940
description: Every annotation for jobs, repeated ones and one-off ones, with each value and an example.
---

These are in `summer-scheduler`. Switch it on with `@Use(Scheduler.class)`. The guide is [Jobs](../jobs/jobs.md).

A repeated job is a method of a component. A one-off job is a class that extends `OneShot`. Times are those of `scheduler.zone`, or else of the computer.

A wrong time or duration does not compile.

## `@Every`

Again and again. The first run is at the start, the next ones at a steady distance. If the job is still running when it is time again, that time is left out.

**Goes on:** a method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | duration | required | how often: `30s`, `10m`, `2h`, `1d`. At least a second |
| `between` | hours | none | only from one time to another, such as `08:00-20:00`. It may go past midnight |
| `on` | `DayOfWeek` | none | only on these days. Without it, every day |

## `@Daily`

Every day at a certain time, or at several.

**Goes on:** a method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | times | required | `03:00`, or `{"08:00", "20:00"}` |

## `@Weekly`

On certain days of the week.

**Goes on:** a method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `on` | `DayOfWeek` | required | the day, or several |
| `at` | times | required | the time, or several |

## `@Monthly`

Once a month.

**Goes on:** a method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `day` | number | required | 1 to 28, or `Monthly.LAST` for the last day of any month |
| `at` | times | required | the time, or several |

## `@Cron`

For what the others cannot say. Six parts: second, minute, hour, day of the month, month, day of the week.

**Goes on:** a method.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the expression. `*`, `?`, ranges, lists, steps, names, `L` and `#` work |

## `@AtStartup`

Also once when the application starts, besides its schedule.

**Goes on:** a method with a schedule. **Values:** none.

All schedules together:

```java Maintenance.java
import static java.time.DayOfWeek.FRIDAY;
import static java.time.DayOfWeek.MONDAY;

@Component
public class Maintenance {

    @Every("10m")
    void sendWhatWaits() {
    }

    @Every(value = "1h", between = "08:00-20:00", on = {MONDAY, FRIDAY})
    void officeHours() {
    }

    @Daily("03:00")
    @AtStartup
    void removeOldLogs() {
    }

    @Weekly(on = MONDAY, at = "09:00")
    void report() {
    }

    @Monthly(day = Monthly.LAST, at = "23:00")
    void closeTheMonth() {
    }

    // half past two on the first Monday of the month
    @Cron("0 30 2 ? * MON#1")
    void somethingSpecial() {
    }
}
```

## `@Except`

Leaves out certain days, such as holidays. A run on such a day is not moved, it does not happen.

**Goes on:** a method with a schedule.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | classes | required | the `DaysOff` components that know the days |

```java Holidays.java
@Component
public class Holidays implements DaysOff {

    @Override
    public boolean includes(LocalDate day) {
        return MonthDay.from(day).equals(MonthDay.of(12, 25));
    }
}
```

```java Opening.java
@Component
public class Opening {

    @Daily("09:00")
    @Except(Holidays.class)
    void openTheShop() {
    }
}
```

## `@SkipMissed`

If the application was off at the time, the run is left out. Without it, the job runs once as soon as the application is back.

**Goes on:** a method with a schedule, or a `OneShot` class, where it is about what `repeat` repeats. **Values:** none.

## `@Overlap`

The next run may start while the last one is still going. Without it, a job never runs twice at the same time, on all your servers together.

**Goes on:** a method with a schedule. **Values:** none.

## `@Job`

The name of the job, for the settings, for `Jobs` and in the database. Without it, the name comes from the class and the method, and a rename of these loses what is
stored.

**Goes on:** a method with a schedule, or a `OneShot` class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | none | the name |
| `formerly` | text | none | the name before, so that what is stored moves along |

## `@Retry`

Tries again when a run throws an exception. Each wait is twice as long as the one before.

**Goes on:** a method with a schedule, or a `OneShot` class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `times` | number | required | how many more times |
| `after` | duration | `30s` | the wait before the first of them |

## `@Timeout`

Stops a run that takes longer. It counts as failed.

**Goes on:** a method with a schedule, or a `OneShot` class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | duration | required | how long it may take |

## `@Lock`

Jobs with the same lock never run at the same time, on all your servers together.

**Goes on:** a method with a schedule, or a `OneShot` class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | text | required | the name of the lock |

## `@Priority`

Who goes first when more jobs are due than may run at once, or when several wait for one lock. A job that runs is never stopped for another.

**Goes on:** a method with a schedule, or a `OneShot` class.

| Value | Type | Default | Meaning |
|---|---|---|---|
| `value` | number | required | the higher number goes first. `Priority.HIGH` is 10, `Priority.NORMAL` is 0, `Priority.LOW` is -10 |

These on a repeated job, and on a one-off job:

```java Sync.java
@Component
public class Sync {

    @Every("15m")
    @Job(value = "sync", formerly = "synchronize")
    @Lock("warehouse")
    @Timeout("5m")
    @Retry(times = 3, after = "1m")
    @Priority(Priority.LOW)
    @SkipMissed
    void sync() {
    }

    @Every("1m")
    @Overlap
    void ping() {
    }
}
```

```java Reminder.java
public record Reminder(String user, String text) {
}
```

```java SendReminder.java
@Job("send-reminder")
@Retry(times = 5)
@Lock("mail")
public class SendReminder extends OneShot<Reminder> {

    @Override
    public void run(Reminder reminder) {
        System.out.println(reminder.user() + ": " + reminder.text());
    }
}
```

```java Reminders.java
@Component
@RequiredArgsConstructor
public class Reminders {
    private final SendReminder sendReminder;

    public void tomorrow(String user, String text) {
        sendReminder.in(user, Duration.ofDays(1), new Reminder(user, text));
    }
}
```
