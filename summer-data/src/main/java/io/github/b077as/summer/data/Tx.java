package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The method runs in a transaction: any exception rolls it back. See {@link Transaction}. */
@Target({ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Tx {
    boolean readOnly() default false;

    /**
     * How long each statement may take, such as {@code "10m"}, in place of {@code db.query.timeout}; {@code "0s"} is no limit. In
     * whole seconds, rounded up. It holds for everything called from the method, except another {@code @Tx} with its own.
     */
    String timeout() default "";
}
