package io.github.b077as.summer.core;

import java.lang.annotation.*;

/**
 * Called after every component is built, in dependency order. No parameters. The web server opens its port and the jobs run
 * only after all of these: for what comes after that, listen to {@link Started}.
 */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface PostInit { }
