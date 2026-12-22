package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Runs the method once a month: {@code @Monthly(day = 1, at = "00:00")}. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Monthly {
    /** The last day of the month, whichever it is. */
    int LAST = -1;

    /** 1 to 28, or {@link #LAST}. Later days do not exist in every month. */
    int day();

    String[] at();
}
