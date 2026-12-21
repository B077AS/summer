package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** Imports components, modules or configuration types from a library. Nothing in a jar is picked up unless it is named here. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Use { Class<?>[] value(); }
