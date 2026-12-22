package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** A relation through the named key fields: on this class for One, on the other for Many. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Link { String[] value(); OnDelete onDelete() default OnDelete.RESTRICT; }
