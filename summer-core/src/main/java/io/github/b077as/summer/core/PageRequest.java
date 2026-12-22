package io.github.b077as.summer.core;

/**
 * Which page of a list is wanted. {@code number} starts at 1. A size over {@value #LARGEST} is lowered to it: the number
 * often comes from a request. Code that wants everything asks for everything.
 */
public record PageRequest(int number, int size) {
    public static final int LARGEST = 1000;

    public PageRequest {
        if (size < 1) throw new IllegalArgumentException("a page holds at least one item");
        size = Math.min(size, LARGEST);
        number = Math.max(1, number);
    }

    public long offset() { return (long) (number - 1) * size; }
}
