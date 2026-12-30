package io.github.b077as.summer.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Answers for an exception thrown while serving any route of the application. The method takes the exception, and may take
 * the {@code Request} and the {@code Response}; it lives in a {@link Controller} or a component. It either returns an
 * {@link HttpError}, or takes the {@code Response}, sets the status, which starts at 500, and returns the body: a record
 * is sent as JSON.
 * <p>
 * It may also return a page (a {@code @View}). The page has the status of the {@link HttpError} it is about, or 500,
 * and only clients that ask for HTML get it: the others are answered as if the method were not there.
 * <p>
 * The closest type wins. An {@link HttpError}, including those the framework throws itself, is only caught by a method
 * that declares {@code HttpError} or a subclass of it, so a method for {@code HttpError} gives all of those a body of the
 * application's own. The headers of the error, such as {@code Retry-After}, are sent whoever writes the body.
 * <p>
 * What a method throws, the same exception again or another one, is answered by another method if one fits, and else as
 * if a route had thrown it. No method is asked twice for one request.
 * <p>
 * An exception that no method answers is a 500 that only says that something went wrong, and is logged. An exception that
 * a method answers is not logged: that is the method's to do.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.METHOD)
public @interface Catch {
}
