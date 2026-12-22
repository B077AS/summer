package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import java.time.DayOfWeek;

/** Runs the method on the given days: {@code @Weekly(on = MONDAY, at = "09:00")}. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Weekly {
    DayOfWeek[] on();

    String[] at();
}
