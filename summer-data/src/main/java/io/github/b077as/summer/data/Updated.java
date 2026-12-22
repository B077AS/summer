package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Set every time the row is saved. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Updated {  }
