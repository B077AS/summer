package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * Kept as JSON in one column: {@code jsonb} on PostgreSQL, {@code json} on MySQL and MariaDB, text elsewhere. On a field, a record
 * component or a {@link Query} method's parameter, of any type json77 can write and read; or once on the type itself.
 */
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface Json { }
