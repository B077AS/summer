package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** An index on a field, or on the named fields of a class. */
@Repeatable(Indexes.class)
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.TYPE}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Index { String[] value() default {}; boolean unique() default false; }
