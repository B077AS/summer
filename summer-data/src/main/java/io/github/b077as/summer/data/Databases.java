package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * Further databases, on the application beside {@code @Use(Database.class)}. {@code @Databases("blog")} makes a second
 * {@link Pool} and {@link Db}, set up by {@code db.blog.url}, {@code db.blog.user} and so on as {@code db.*} sets up the
 * first; its schema changes are in {@code db/blog/changes}. A table says it lives there with
 * {@code @Table(db = "blog")}, and its repository follows. A {@code Db} parameter named {@code blog} or {@code blogDb} is
 * that database. A transaction writes to one database only: there is no commit that covers two.
 */
@Target(ElementType.TYPE) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Databases { String[] value(); }
