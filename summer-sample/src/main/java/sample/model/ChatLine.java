package sample.model;

import io.github.b077as.summer.web.Length;

/** What somebody says in the chat. */
public record ChatLine(@Length(min = 1, max = 500) String text) { }
