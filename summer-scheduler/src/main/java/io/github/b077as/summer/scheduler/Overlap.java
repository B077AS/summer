package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Lets a repeating job start while its previous run is still going. Without it, a job never runs twice at once, on
 * the whole cluster. An overlapping job is not run again if its instance dies. */
@Retention(RetentionPolicy.CLASS)
@Target({ElementType.METHOD})
public @interface Overlap {

}
