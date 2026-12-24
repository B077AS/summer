package io.github.b077as.summer.stomp;

import java.lang.annotation.*;

/**
 * A method that receives what clients {@code SEND} to a destination. Its one parameter is the message: a {@code String},
 * or a class or record read from JSON, whose constraints are checked as for a route. It may also take the {@code Request} that opened the connection. To answer, publish
 * with {@link Stomp#send}. Clients can send only to destinations that have such a method.
 */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Topic { String value(); }
