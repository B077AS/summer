package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The SQL of a repository method. Parameters are bound by name. */
@Target({ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Query { String value(); }
