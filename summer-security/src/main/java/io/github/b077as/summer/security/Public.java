package io.github.b077as.summer.security;

import java.lang.annotation.*;

/**
 * Anyone may call this route, or every route of this class. A role or permission that a {@link SecurityRules} group asks
 * for on the path still applies.
 */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Public { }
