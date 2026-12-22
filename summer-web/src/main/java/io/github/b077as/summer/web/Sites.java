package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** What several {@link Site} annotations are. */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Sites { Site[] value(); }
