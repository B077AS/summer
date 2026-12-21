package io.github.b077as.summer.core;

import java.lang.annotation.*;

/**
 * The component exists only if every given condition holds. {@code missing} and {@code classPresent} are decided at build time,
 * {@code property} and {@code profile} at startup.
 */
@Target({ElementType.TYPE, ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface When {
    String property() default "";
    /** Required value of {@link #property()}; empty means "set and not false". */
    String is() default "";
    String profile() default "";
    /** Only if no other component of this type exists (a library default). */
    Class<?> missing() default void.class;
    /** Only if the compiler can see this class. */
    String classPresent() default "";
}
