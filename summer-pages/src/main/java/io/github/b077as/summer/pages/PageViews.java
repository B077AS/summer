package io.github.b077as.summer.pages;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;
import io.github.b077as.summer.core.PageRenderer;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.web.CurrentSite;
import io.github.b077as.summer.web.SiteUrl;

import java.time.ZoneId;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * What the pages of the application have in common: every {@code @View}, to be rendered outside a request, every
 * {@link EveryPage}, the time zone and the public address. The generated wiring fills it.
 */
@Component
public class PageViews implements PageRenderer {
    /** For a page that is written by calling its generated class, in a request. */
    static final ScopedValue<PageViews> CURRENT = ScopedValue.newInstance();

    private final Map<Class<?>, BiFunction<Object, Locale, String>> views = new HashMap<>();
    private final Map<Class<?>, Supplier<?>> data = new HashMap<>();
    /** The public address by site; the main one is "". */
    private final Map<String, String> addresses = new HashMap<>();
    final ZoneId zone;

    public PageViews(@Config("pages.zone") @Default("") String zone, Settings settings) {
        this.zone = zone.isEmpty() ? ZoneId.systemDefault() : ZoneId.of(zone);
        settings.under("web").forEach((key, value) -> {
            String site = key.equals("url") ? "" : key.startsWith("sites.") && key.endsWith(".url") ? key.substring(6, key.length() - 4) : null;
            if (site != null && !value.isBlank()) addresses.put(site, SiteUrl.base("web." + key, value));
        });
    }

    /** @param addressed whether the page writes full addresses, which needs {@code web.url} */
    public <T> void register(Class<T> type, BiFunction<T, Locale, String> view, boolean addressed) {
        if (addressed && addresses.isEmpty()) {
            throw new IllegalStateException("set web.url to the public address of the site, such as https://example.com: " + type.getSimpleName()
                    + " uses <sm-seo> or url(), which write full addresses");
        }
        views.put(type, (page, locale) -> view.apply(type.cast(page), locale));
    }

    /** An {@link EveryPage}: looked up when a page shows it, which is after everything has started. */
    public <T> void data(Class<T> type, Supplier<T> component) { data.put(type, component); }

    /** Null if the application left the component out, as with {@code @When}: then it shows nothing. */
    <T> T data(Class<T> type) {
        Supplier<?> found = data.get(type);
        if (found == null) throw new IllegalStateException(type.getName() + " is not an @EveryPage of this application");
        return type.cast(found.get());
    }

    /** In a request that of its site, elsewhere that of the main one. */
    String url(String path) {
        String site = CurrentSite.current();
        String base = addresses.get(site);
        if (base == null) throw new IllegalStateException("url('" + path + "'): set " + (site.isEmpty() ? "web.url" : "web.sites." + site + ".url"));
        return SiteUrl.of(base, path);
    }

    @Override public String html(Object page, Locale locale) {
        BiFunction<Object, Locale, String> view = views.get(page.getClass());
        if (view == null) throw new IllegalArgumentException(page.getClass().getName() + " is not a @View of this application");
        return ScopedValue.where(CURRENT, this).call(() -> view.apply(page, locale));
    }
}
