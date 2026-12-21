package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** A factory method in a {@link Module}. The component is named after the method. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Provide {
    /** A new instance for every injection point and every {@code Provider.get()}. Such instances are not closed by the container. */
    boolean each() default false;
    /** Created on first use instead of at startup. */
    boolean lazy() default false;
}
