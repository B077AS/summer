package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Several {@link Index} on one class. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Indexes { Index[] value(); }
