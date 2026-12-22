package sample.model;

import io.github.b077as.summer.openapi.Example;
import io.github.b077as.summer.web.Length;
import io.github.b077as.summer.web.Pattern;

/**
 * The body of {@code POST /notes}, and the form at {@code /board}.
 *
 * @param text what to remember
 */
public record NewNote(@Example("buy milk") @Length(min = 1, max = 500) @Pattern("(?s).*\\S.*") String text) { }
