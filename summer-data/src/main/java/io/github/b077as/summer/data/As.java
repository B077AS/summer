package io.github.b077as.summer.data;

import java.lang.annotation.*;

/**
 * How a type of your own is kept in a column. On a field, a record component or a {@link Query} method's parameter; or once on
 * the type itself, which then works wherever it is used, as an {@link Id} too.
 */
@Target({ElementType.TYPE, ElementType.FIELD, ElementType.RECORD_COMPONENT, ElementType.PARAMETER}) @Retention(RetentionPolicy.CLASS) @Documented
public @interface As { Class<? extends ColumnType<?, ?>> value(); }
