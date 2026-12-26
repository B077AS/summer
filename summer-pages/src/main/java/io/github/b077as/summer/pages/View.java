package io.github.b077as.summer.pages;

import java.lang.annotation.*;

/**
 * A page: a class whose template is {@code templates/<value>.html}. A route that returns it answers with HTML.
 *
 * <pre>{@code
 * @View("orders")
 * @Getter
 * @Setter
 * public class OrdersPage {
 *     private List<Order> orders;
 *     private String currency;
 * }
 * }</pre>
 *
 * The template shows its attributes by name, as {@code {currency}}: whatever has a getter, any other public method that takes
 * nothing, and fields that are not private. One that was never set shows nothing. What several pages have in common can be in a
 * class they extend. A record works too, and then none can be forgotten.
 *
 * <p>These are there each time the page is loaded. For what is to be shown once, such as "saved", see {@link Redirect#once}.
 *
 * <p>Components come from {@code templates/components/}; {@link #components()} names a folder that is looked in first, to
 * swap some of them (a theme).
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface View {
    String value();

    String components() default "";
}
