package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Changes a column's name, or the digits of a {@code BigDecimal}. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Column { String value() default ""; int precision() default 19; int scale() default 4; }
