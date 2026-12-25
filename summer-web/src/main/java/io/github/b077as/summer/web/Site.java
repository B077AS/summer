package io.github.b077as.summer.web;

import java.lang.annotation.*;

/**
 * A further website served by the same application, on the application class. {@code @Site("blog")}, and
 * {@code @Controller(value = "/", site = "blog")} puts a controller on it instead of on the main one. Each site has its own
 * routes and listens on {@code server.sites.blog.port}, or shares the main port and answers for the host name
 * {@code server.sites.blog.domain}, or several with commas. Its static files are in {@code src/main/resources/static/blog}, or where
 * {@code web.sites.blog.static.dir} says; every other {@code web.*} property is shared, and can be said again for one site
 * under {@code web.sites.blog.}.
 * <p>
 * Components, filters and users are those of the one application. With {@code summer-security}, a session is good only on
 * the site that started it, and a path rule that opens something counts on the main site only, unless written under
 * {@code rules.site("blog")}. {@code use} lists controllers of a library to serve here as well, such as {@code FormLogin}.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented @Repeatable(Sites.class)
public @interface Site {
    String value();

    Class<?>[] use() default {};
}
