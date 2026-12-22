package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The method runs in a transaction: any exception rolls it back. See {@link Transaction}. */
@Target({ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Tx { boolean readOnly() default false; }
