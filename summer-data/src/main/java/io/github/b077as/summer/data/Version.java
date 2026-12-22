package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** Counts saves. Saving an object that someone else saved meanwhile fails. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Version {  }
