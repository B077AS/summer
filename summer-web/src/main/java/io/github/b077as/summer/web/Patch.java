package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** Answers PATCH on the controller's prefix plus this path; {@code {name}} is a path variable. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Patch { String value() default ""; }
