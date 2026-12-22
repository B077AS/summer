package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * A class or record that is a table. The name is the class name in snake_case unless given. {@code db} names one of the
 * application's further {@link Databases}; empty is the main one.
 */
@Target({ElementType.TYPE}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Table {
    String value() default "";

    String db() default "";
}
