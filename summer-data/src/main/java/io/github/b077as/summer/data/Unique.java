package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** No two rows have the same value. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Unique {  }
