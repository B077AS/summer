package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The old name of a table, field or enum constant that was renamed, so that its data is kept. */
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Was { String value(); }
