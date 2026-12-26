package io.github.b077as.summer.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The largest body a route takes, instead of {@code server.max-body-bytes}. More is answered with 413.
 *
 * <pre>{@code
 * @Post("/videos")
 * @MaxBody("2GB")
 * void add(Upload video) throws IOException {
 *     video.saveTo(folder.resolve(UUID.randomUUID() + ".mp4"));
 * }
 * }</pre>
 *
 * A body larger than {@code server.max-body-bytes} never is in memory: an {@link Upload} goes to a temporary file, and an
 * {@code InputStream} parameter reads what arrives. Who may call the route is checked first, before the body is read. A
 * parameter that is read from JSON does need the whole body in memory, up to this size.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.CLASS)
@Documented
public @interface MaxBody {
    /** A size such as {@code 500KB}, {@code 20MB} or {@code 2GB}; 1 KB is 1024 bytes. */
    String value();
}
