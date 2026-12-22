package sample.model;

import io.github.b077as.summer.openapi.Example;
import io.github.b077as.summer.web.Length;

/**
 * The body of {@code POST /notes}.
 *
 * @param text what to remember
 */
public record NewNote(@Example("buy milk") @Length(min = 1, max = 500) String text) { }
