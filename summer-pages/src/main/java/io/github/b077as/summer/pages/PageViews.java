package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.PageRenderer;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;

/** Every {@code @View} of the application, to be rendered outside a request. The generated wiring fills it. */
@Component
public class PageViews implements PageRenderer {
    private final Map<Class<?>, BiFunction<Object, Locale, String>> views = new HashMap<>();

    private final ZoneId zone;

    public PageViews(@Config("pages.zone") @Default("") String zone) {
        this.zone = zone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(zone);
    }

    public <T> void register(Class<T> type, BiFunction<T, Locale, String> view) {
        views.put(type, (page, locale) -> view.apply(type.cast(page), locale));
    }

    @Override public String html(Object page, Locale locale) {
        BiFunction<Object, Locale, String> view = views.get(page.getClass());
        if (view == null) throw new IllegalArgumentException(page.getClass().getName() + " is not a @View of this application");
        // a request has bound it already; a job, or a thread of its own, has not
        return ScopedValue.where(PageFilter.ZONE, zone).call(() -> view.apply(page, locale));
    }
}
