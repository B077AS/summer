package io.github.b077as.summer.data;

/**
 * Turns a {@code T} of the application into a column, {@code C}, and back. {@code C} is anything a column can be by itself: text, a
 * number, a boolean, an enum, a {@code UUID}, {@code java.time}, {@code byte[]}. Neither method is given a null: a null stays one.
 * <pre>{@code
 * public class CentsColumn implements ColumnType<Money, Long> {
 *     public Long write(Money value) {
 *         return value.cents();
 *     }
 *
 *     public Money read(Long column) {
 *         return new Money(column);
 *     }
 * }
 * }</pre>
 * It needs a constructor without arguments, and one object of it serves every thread. Put it to use with {@link As}.
 */
public interface ColumnType<T, C> {
    C write(T value);

    T read(C column);
}
