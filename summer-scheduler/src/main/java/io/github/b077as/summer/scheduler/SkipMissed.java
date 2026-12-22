package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** A time that passed while the application was off is left out. Without it the job runs once at start. */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD})
public @interface SkipMissed {

}
