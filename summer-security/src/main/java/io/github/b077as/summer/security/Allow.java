package io.github.b077as.summer.security;

import java.lang.annotation.*;

/**
 * Only logged-in callers: {@code @Allow}. With roles, only those holding one of them: {@code @Allow("admin")},
 * {@code @Allow({"admin", "accountant"})}. On a method it replaces what the class says.
 */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Allow { String[] value() default {}; }
