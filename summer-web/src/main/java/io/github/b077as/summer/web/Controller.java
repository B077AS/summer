package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** A component whose methods answer requests. The value is a path prefix. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Controller { String value() default ""; }
