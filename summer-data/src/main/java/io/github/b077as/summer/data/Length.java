package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The longest a string column may be: 255 unless said. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Length { int max(); }
