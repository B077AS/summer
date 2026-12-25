package io.github.b077as.summer.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Answers for an exception thrown while serving any route of the application. The method takes the exception, and may take
 * the {@code Request} and the {@code Response}; it lives in a {@link Controller} or a component. It either returns an
 * {@link HttpError}, or takes the {@code Response} and sets the status, which starts at 500.
 * <p>
 * It may also return a page (a {@code @View} record). The page has the status of the {@link HttpError} it is about, or 500,
 * and only clients that ask for HTML get it: the others are answered as if the method were not there.
 * <p>
 * The closest type wins. An {@link HttpError}, including those the framework throws itself, is only caught by a method
 * that declares {@code HttpError} or a subclass of it.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Catch {
}
