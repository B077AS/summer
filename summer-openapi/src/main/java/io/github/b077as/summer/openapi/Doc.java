package io.github.b077as.summer.openapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Text for the API description, for those who do not use Javadoc for it. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD, ElementType.PARAMETER, ElementType.RECORD_COMPONENT, ElementType.FIELD})
public @interface Doc {
    /** On a route, its title; on anything else, its description. */
    String value() default "";

    /** The long text of a route. */
    String description() default "";

    /** The content type of an answer the route writes itself, such as {@code application/pdf}. */
    String produces() default "";
}
