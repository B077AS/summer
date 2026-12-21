package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** Answers DELETE on the controller's prefix plus this path; {@code {name}} is a path variable. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Delete { String value() default ""; }
