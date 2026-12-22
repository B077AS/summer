package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Part of the primary key. A single UUID, long or int is generated when unset. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Id {  }
