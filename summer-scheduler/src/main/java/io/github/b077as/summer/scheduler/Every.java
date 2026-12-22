package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import java.time.DayOfWeek;

/** Runs the method again and again: {@code @Every("10m")}. The first run is at once, the next ones on a steady grid; a
 * time that falls while the job is still running is skipped, not queued. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Every {
    /** How often: {@code 30s}, {@code 10m}, {@code 2h}, {@code 1d}. At least a second. */
    String value();

    /** Only inside these hours, both ends included: {@code 08:00-20:00}. It may cross midnight ({@code 22:00-06:00}). */
    String between() default "";

    /** Only on these days. */
    DayOfWeek[] on() default {};
}
