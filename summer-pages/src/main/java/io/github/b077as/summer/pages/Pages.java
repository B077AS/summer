package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Module;
import io.github.b077as.summer.core.Use;

/**
 * {@code @Use(Pages.class)}: serves {@code /summer/htmx.js} and {@code /summer/pages.js}, and lets
 * {@link Redirect} work from htmx and modals. Property: {@code pages.zone}, the time zone dates are shown in.
 */
@Module
@Use({PageFilter.class, PageViews.class})
public class Pages {
    private Pages() { }
}
