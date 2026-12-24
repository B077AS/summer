package io.github.b077as.summer.scheduler;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Leaves out these {@link DaysOff}: {@code @Daily("09:00") @Except(ItalianHolidays.class)}. */
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Except {
    Class<? extends DaysOff>[] value();
}
