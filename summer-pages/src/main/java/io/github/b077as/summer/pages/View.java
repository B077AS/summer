package io.github.b077as.summer.pages;

import java.lang.annotation.*;

/**
 * A page: a record whose template is {@code templates/<value>.html}. A route that returns it answers with HTML.
 * Components come from {@code templates/components/}; {@link #components()} names a folder that is looked in first, to
 * swap some of them (a theme).
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface View {
    String value();

    String components() default "";
}
