package io.github.b077as.summer.openapi;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Documentation for a controller, kept out of it: an interface (or class) with a method for each route it says
 * something about, with the same name and parameters. A method that matches no route does not build. */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE})
public @interface DocsFor {
    Class<?> value();
}
