package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Runs the method every day at the given time or times: {@code @Daily("03:00")}. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Daily {
    String[] value();
}
