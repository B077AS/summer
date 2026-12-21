package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** Called after every component is built, in dependency order. No parameters. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Start { }
