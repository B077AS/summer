package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** A component: created once, by its only non-private constructor. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Component { }
