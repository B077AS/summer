package io.github.b077as.summer.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * After this method, what a {@link Cached} method of the same class returned is loaded again. In a transaction: once it has ended,
 * and before what waits for it to commit, such as the listeners of its events.
 * <p>
 * It forgets the result for the same arguments. Each parameter of the cached method is looked for among those of this one, by its
 * name and type, and then inside them: with {@code save(Product product)}, the {@code id} is {@code product.id()}.
 * It can be there several times: for one result, and for all of another method.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
@Documented
@Repeatable(ForgetsEach.class)
public @interface Forgets {
    /** The names of the cached methods. */
    String[] value();

    /** Forgets all their results, whatever the arguments were. */
    boolean all() default false;
}
