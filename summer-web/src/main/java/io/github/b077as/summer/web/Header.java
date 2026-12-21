package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** Binds a parameter from a request header. */
@Target(ElementType.PARAMETER) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Header { String value(); }
