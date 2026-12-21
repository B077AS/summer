package io.github.b077as.summer.core;

import java.util.function.Function;

/** Text to value. {@code expected} is what an error message says should have been written. */
public record Converter<T>(String expected, Function<String, T> parse) { }
