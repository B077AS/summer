package sample;

import io.github.b077as.summer.web.Length;

/** The body of {@code POST /notes}. */
public record NewNote(@Length(min = 1, max = 500) String text) { }
