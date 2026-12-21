package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** The number of characters of a string, or of elements of a collection. */
@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Length {
    int min() default 0;

    int max() default Integer.MAX_VALUE;
}
