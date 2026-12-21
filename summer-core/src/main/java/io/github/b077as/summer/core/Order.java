package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** Position in an injected {@code List} and among event listeners: lower comes first. Default 0. */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Order { int value(); }
