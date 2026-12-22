package io.github.b077as.summer.openapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** An error a route answers with. Javadoc says the same with {@code @throws}. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
@Repeatable(Failures.class)
public @interface Failure {
    Class<? extends Throwable> value();

    String when() default "";

    /** Only for an exception whose status the build cannot tell. */
    int status() default 0;
}
