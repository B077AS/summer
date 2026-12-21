package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** One instance per {@link RequestScope}. Singletons reach it through {@code Provider<T>}. */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface PerRequest { }
