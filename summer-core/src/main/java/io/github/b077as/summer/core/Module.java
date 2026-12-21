package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** A class whose {@link Provide} methods create components for types you do not own. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Module { }
