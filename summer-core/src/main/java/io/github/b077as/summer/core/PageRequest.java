package io.github.b077as.summer.core;

/** Which page of a list is wanted. {@code number} starts at 1. */
public record PageRequest(int number, int size) {
    public PageRequest {
        if (size < 1) throw new IllegalArgumentException("a page holds at least one item");
        number = Math.max(1, number);
    }

    public long offset() { return (long) (number - 1) * size; }
}
