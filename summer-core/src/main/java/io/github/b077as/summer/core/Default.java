package io.github.b077as.summer.core;

import java.lang.annotation.*;

/** Value used when a configuration key is absent, written as it would be in a properties file. */
@Target({ElementType.RECORD_COMPONENT, ElementType.PARAMETER, ElementType.FIELD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Default { String value(); }
