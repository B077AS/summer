package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * A record that queries can return. Each component takes the column of the same name, written {@code like_this} for a
 * component {@code likeThis}. The code that reads it is written at build time.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Row { }
