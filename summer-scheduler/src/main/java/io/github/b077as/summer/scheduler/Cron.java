package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** The way out for what {@link Every}, {@link Daily}, {@link Weekly} and {@link Monthly} cannot say. Six fields: second,
 * minute, hour, day of month, month, day of week. {@code *}, {@code ?}, ranges, lists, steps, names, {@code L} and
 * {@code #} work as in other schedulers. When the clocks change, a schedule for every hour goes by elapsed time, and one for certain hours
 * runs once, as the others do. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Cron {
    String value();
}
