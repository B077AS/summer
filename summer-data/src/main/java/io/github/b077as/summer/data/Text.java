package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Text of any length. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Text {  }
