package io.github.b077as.summer.core;

import java.util.Locale;

/**
 * Renders a page record to HTML outside a request, for something like an e-mail. {@code summer-pages} provides it for
 * every {@code @View} of the application.
 */
public interface PageRenderer {
    String html(Object page, Locale locale);
}
