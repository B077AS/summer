package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** An event listener: one parameter, the event type. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface On {
    /** Run on a new virtual thread; failures are logged instead of reaching the publisher. */
    boolean async() default false;
}
