package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Relations to fetch with the rows: one more query each. */
@Target({ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Load { String[] value(); }
