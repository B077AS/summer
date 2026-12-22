package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** A class or record that is a table. The name is the class name in snake_case unless given. */
@Target({ElementType.TYPE}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Table { String value() default ""; }
