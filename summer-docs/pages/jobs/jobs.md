---
title: Jobs
group: Jobs and mail
position: 500
description: Do something every night, or once in an hour, or for each customer at their own time. Also with several servers.
---

Add `summer-scheduler` to your `pom.xml`:

```xml
<dependency>
    <groupId>io.github.b077as.summer</groupId>
    <artifactId>summer-scheduler</artifactId>
</dependency>
```

And `Scheduler.class` to your modules.

## Again and again

A method with a schedule, in any component:

```java Maintenance.java
import static java.time.DayOfWeek.*;

@Component
public class Maintenance {

    @Every("10m")
    void sendWhatWaits() {
    }

    @Daily("03:00")
    void deleteOldLogs() {
    }

    @Weekly(on = MONDAY, at = "09:00")
    void report() {
    }

    @Monthly(day = 1, at = "00:30")
    void newMonth() {
    }

    @Every(value = "15m", between = "08:00-20:00", on = {MONDAY, TUESDAY, WEDNESDAY, THURSDAY, FRIDAY})
    void officeHours() {
    }
}
```

`@Every` runs for the first time right at the start. The others wait for their time. `@AtStartup` next to them adds a run at the start.

For anything that these cannot say there is `@Cron("0 30 2 ? * MON#1")`: here, half past two on the first Monday of the month.

The times are those of your computer. To be sure, name the zone: `scheduler.zone=Europe/Rome`.

## Once, later

Something should happen for this customer, at that time. That is a class, with the data it needs:

```java Reminder.java
public record Reminder(String email, String text) {
}
```

```java SendReminder.java
@Job("send-reminder")
public class SendReminder extends OneShot<Reminder> {

    @Override
    public void run(Reminder reminder) {
        System.out.println("to " + reminder.email() + ": " + reminder.text());
    }
}
```

```java Appointments.java
@Component
@RequiredArgsConstructor
public class Appointments {
    private final SendReminder sendReminder;

    public void book(long id, Instant when, String email) {
        sendReminder.at(id, when.minus(Duration.ofDays(1)), new Reminder(email, "see you tomorrow"));
    }

    public void cancel(long id) {
        sendReminder.cancel(id);
    }
}
```

The first value is the **key**. It says what this is about, and there is one run for each. If the appointment moves, call `at` again: the new time replaces the old one.

| Method | Does |
|---|---|
| `at(key, time, data)` | runs at this time |
| `in(key, duration, data)` | runs after this long |
| `now(key, data)` | runs right away, in the background. `false` if this key is already waiting or running |
| `repeat(key, schedule, data)` | runs again and again, for this key only |
| `cancel(key)` | forgets it |
| `state(key)` | `WAITING`, `RUNNING` or `FAILED`, or empty when it is done |

With `repeat`, each customer chooses their own time. The schedule is a text, so it can come from a form: `daily 08:00 in Europe/Rome`. All ways to write one are in the
[settings](../reference/settings.md#scheduler).

## When something goes wrong

```java Import.java
@Component
public class Import {

    @Every("1h")
    @Retry(times = 3, after = "1m")
    @Timeout("10m")
    void run() {
    }

    @On
    void failed(JobFailed event) {
        if (!event.willRetry()) {
            System.out.println(event.name() + " has failed: " + event.error());
        }
    }
}
```

An exception goes into the log, and the job runs again at its next time. `@Retry` tries sooner: here after one, two and four minutes. `@Timeout` stops a run that hangs.

A one-off job that has failed for good stays there as `FAILED`, so that you can see it.

## Never twice at the same time

A job that is still running is not started again; that time is left out. If you do want that, say `@Overlap`.

Two **different** jobs that must not run together get the same lock:

```java Sync.java
@Component
public class Sync {

    @Every("10m")
    @Lock("warehouse")
    void send() {
    }

    @Daily("04:00")
    @Lock("warehouse")
    @Priority(Priority.HIGH)
    void count() {
    }
}
```

## The application was off

If a time has passed while it was off, the job runs once as soon as it is back. `@SkipMissed` leaves it out instead.

For this, Summer has to remember jobs over a restart. One line keeps them in your database:

```properties
scheduler.store=database
```

You need it for all one-off jobs that matter.

## Several servers

With `scheduler.store=database`, each job runs on **one** of them. If a server dies in the middle, another one takes over after a minute.

> [!NOTE]
> So it can happen, rarely, that a job runs twice. Write it so that this does no harm: "set to paid" and not "add 10".

## Holidays

```java Holidays.java
@Component
public class Holidays implements DaysOff {

    @Override
    public boolean includes(LocalDate day) {
        return day.getMonth() == Month.DECEMBER && day.getDayOfMonth() == 25;
    }
}
```

```java Shop.java
@Component
public class Shop {

    @Daily("09:00")
    @Except(Holidays.class)
    void open() {
    }
}
```

## Look, pause, start

Every job has a name: `shop.open` for the one above, or the one from `@Job`. Take `Jobs` to work with them:

```java JobsController.java
@Controller("/admin/jobs")
@RequiredArgsConstructor
public class JobsController {
    private final Jobs jobs;

    @Get
    List<JobInfo> all() {
        return jobs.list();
    }

    @Post("/{name}/run")
    void run(String name) {
        jobs.runNow(name);
    }

    @Post("/{name}/pause")
    void pause(String name) {
        jobs.pause(name);
    }

    @Post("/{name}/resume")
    void resume(String name) {
        jobs.resume(name);
    }
}
```

`JobInfo` has the last and the next time, and the last mistake.

Another time, or none at all, on one server only:

```properties
scheduler.jobs.shop.open.schedule=daily 10:00
scheduler.jobs.sync.send.enabled=false
```

## In a test

Nobody wants to wait until three at night. With `scheduler.manual=true` the time stands still until you move it:

```java ShopTest.java
@SummerTest(value = Main.class, properties = "scheduler.manual=true")
class ShopTest {

    @Test
    void aDayPasses(Jobs jobs) {
        jobs.advance(Duration.ofHours(24));

        assertTrue(jobs.list().stream().allMatch(job -> job.failed() == 0));
    }
}
```

```java Main.java
@App
@Use({ServerModule.class, Scheduler.class})
public class Main {
    void main(String[] args) {
        Summer.run(args);
    }
}
```

Everything that would have happened in a day has run after that line.

## Without Summer

The scheduler also works in any other Java 25 program:

```java
Jobs jobs = Jobs.builder()
        .database(dataSource)
        .repeat("purge", "daily 03:00", () -> purge())
        .start();
```
