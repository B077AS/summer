package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** The bounds of a number, both included. */
@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Range {
    long min() default Long.MIN_VALUE;

    long max() default Long.MAX_VALUE;
}
