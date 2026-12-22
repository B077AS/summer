package io.github.b077as.summer.security;

import java.lang.annotation.*;

/** Only logged-in callers holding this permission, such as {@code @Can("invoice:write")}. */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Can { String value(); }
