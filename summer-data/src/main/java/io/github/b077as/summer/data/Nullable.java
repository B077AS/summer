package io.github.b077as.summer.data;

import java.lang.annotation.*;

/** The column may hold null. Without it, or Optional, it may not. */
@Target({ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.TYPE_USE}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Nullable {  }
