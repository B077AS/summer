package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * The SQL of a repository method, any that the database takes. Parameters are bound by name.
 * <p>
 * What the method returns says what is read: rows as a {@link Table}, a record or a single value, alone or in a {@code List},
 * {@code Optional} or {@code Page}. A record's components, and a table's fields, take the columns of the same name
 * ({@code createdAt} is {@code created_at}). A statement that changes rows returns their number, whether there were any
 * ({@code boolean}), or nothing; with {@code returning} it returns rows. {@code void} is right for any statement.
 * <p>
 * A name or column that does not exist stops the application at its start.
 */
@Target({ElementType.METHOD}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Query { String value(); }
