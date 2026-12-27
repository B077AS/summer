package io.github.b077as.summer.core;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An event that happens on every server of the application: {@link Events#publish} calls the {@link On} methods here and, with
 * {@code events.store=database} or {@code redis}, those of the other servers too.
 *
 * <pre>{@code
 * @Shared
 * public record Posted(String room, String text) {
 * }
 * }</pre>
 *
 * The others get a copy made from JSON, a moment later. Published inside a transaction, the event happens once that has committed, and
 * never if it does not. A server that is down misses it: what must not be lost belongs into a table or a job. What may happen only
 * once, such as sending a mail, does not belong into a listener of it, which runs on each server.
 * <p>
 * It stands on the class or record that is published, not on something that one extends.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Shared { }
