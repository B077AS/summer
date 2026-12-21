package io.github.b077as.summer.web;

import java.lang.annotation.*;

/** Binds a parameter from a request cookie. {@link SetCookie} writes one. */
@Target(ElementType.PARAMETER) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Cookie { String value(); }
