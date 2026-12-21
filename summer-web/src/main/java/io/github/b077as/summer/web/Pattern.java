package io.github.b077as.summer.web;

import java.lang.annotation.*;

/**
 * The whole string must match this regular expression. A badly written expression can take very long on hostile input:
 * put a {@link Length} next to it, which is checked first.
 */
@Target(ElementType.TYPE_USE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Pattern { String value(); }
