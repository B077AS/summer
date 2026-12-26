package io.github.b077as.summer.test;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Starts the application for each test method and closes it afterwards. A test method may take a {@link TestClient},
 * the {@code Container}, or any component.
 *
 * <pre>{@code
 * @SummerTest(NotesApp.class)
 * class NotesTest {
 *     @Test
 *     void listed(TestClient client) {
 *         client.get("/notes").send().expect(200);
 *     }
 * }
 * }</pre>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(SummerExtension.class)
public @interface SummerTest {
    /** The {@code @App} class. */
    Class<?> value();

    /** {@code key=value}, overriding the application's own. */
    String[] properties() default {};

    /** True to go through a real server on a free port; by default requests are handed to the application directly. */
    boolean server() default false;
}
