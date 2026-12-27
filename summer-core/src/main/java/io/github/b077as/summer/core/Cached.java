package io.github.b077as.summer.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Keeps what a method of a component returns, and returns that to the next caller with the same arguments.
 *
 * <pre>{@code
 * @Cached("10m")
 * public Product product(long id) {
 *     return products.get(id);
 * }
 *
 * @Forgets("product")
 * public void rename(long id, String name) {
 *     products.rename(id, name);
 * }
 * }</pre>
 *
 * All callers get the same object: return records and lists that nobody changes. Callers that come while it is being loaded wait
 * for that. Nothing is kept of an exception, of null and of an empty {@code Optional}. Inside a transaction that can write, the method
 * always runs.
 * <p>
 * What the method returns must depend on its parameters only. Who is asking is not one of them: {@code Auth.user()} throws in here.
 * <p>
 * {@code cache.store} says where it is kept: {@code memory}, for each server by itself, or {@code redis}, for all of them.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
@Documented
public @interface Cached {
    /** How long, such as {@code 30s}, {@code 10m} or {@code 1d}. */
    String value();

    /** For how many different arguments at most, in the memory of each server. Then what was not used for the longest time goes. */
    int max() default 10_000;
}
