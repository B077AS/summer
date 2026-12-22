package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** On a {@link OneShot} class, or beside {@link Every} and its like: the name the job is stored, configured and controlled
 * by. Without it the name comes from the class and method, and renaming one of them loses the job's state. */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.TYPE, ElementType.METHOD})
public @interface Job {
    String value() default "";

    /** The name it had before, so that its state moves with it. */
    String formerly() default "";
}
