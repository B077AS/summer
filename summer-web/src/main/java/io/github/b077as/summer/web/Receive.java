package io.github.b077as.summer.web;

import java.lang.annotation.*;

/**
 * A method that receives one type of message of a {@link JsonSocket}: the {@code value} is the {@code type} in the message.
 *
 * <pre>{@code
 * @Receive("TYPING")
 * void typing(Typing message, Member from) {
 *     ...
 * }
 * }</pre>
 *
 * Its parameters, each optional and in any order, are the payload (a class or record; its constraints are checked), what
 * the socket's {@code connected} returned for the sender, and the {@code WebSocket}. {@code @Allow}, {@code @Can} and
 * {@code @Limit} work as on a route; a method that has none is open to whoever could open the socket.
 */
@Target(ElementType.METHOD) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Receive {
    String value();

    /** Which socket. Needed only outside a {@link JsonSocket}, when the application has several. */
    Class<?> on() default JsonSocket.class;
}
