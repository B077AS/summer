package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Also runs the method once when the application starts, beside its schedule. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface AtStartup {

}
