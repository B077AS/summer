package io.github.b077as.summer.core;

import java.lang.annotation.*;

/**
 * Typed configuration. On a record or class: binds the properties under the prefix. On a constructor or {@code @Provide}
 * parameter: binds that one key or subtree.
 */
@Target({ElementType.TYPE, ElementType.PARAMETER, ElementType.FIELD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Config { String value(); }
