package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Part of the primary key. A single one is generated when unset: a long or int is numbered by the database, a UUID is made by {@code save}. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Id {  }
