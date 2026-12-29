package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** Called at shutdown, in reverse creation order. No parameters. Must tolerate a component whose start never ran. */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface PreDispose { }
