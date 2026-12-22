package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Set when the row is first saved. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Created {  }
