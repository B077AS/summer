package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Which job goes first when more are due than may run at once ({@code scheduler.max-running}), or when several wait for one
 * {@link Lock}. The higher number does; without it a job is {@link #NORMAL}. A run under way is never stopped for another, and
 * a job of low priority may wait for as long as there is something above it.
 */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Priority {
    int HIGH = 10;
    int NORMAL = 0;
    int LOW = -10;

    int value();
}
