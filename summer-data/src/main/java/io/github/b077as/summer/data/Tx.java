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

    /**
     * Whose connections it uses: {@code "documents"} is the pool of {@code db.pools.documents=100}. What needs many of them, or must
     * always get one, then neither takes them from the rest nor waits for it. It holds for everything called from the method. One that
     * joins a transaction already running stays on the connection of that one.
     */
    String pool() default "";
}
