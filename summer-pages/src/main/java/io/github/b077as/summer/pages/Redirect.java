package io.github.b077as.summer.pages;

import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code return new Redirect("/orders")}: sends the browser to another page of this application, from a route, a modal or an
 * htmx request. It may also be thrown. Only paths of this application are accepted, so a value taken from a request cannot
 * send a user elsewhere.
 */
public final class Redirect extends HttpError {
    private static final long serialVersionUID = 1L;
    private final String location;
    private final LinkedHashMap<String, String> once = new LinkedHashMap<>();
    private String cookie;

    public Redirect(String location) { this(Status.SEE_OTHER, "see other", location); }

    private Redirect(Status status, String detail, String location) {
        super(status, detail);
        if (!location.startsWith("/") || location.startsWith("//") || location.chars().anyMatch(c -> c <= 0x20 || c == '\\' || c >= 0x7f)) {
            throw new IllegalArgumentException("a redirect goes to a path of this application: /...");
        }
        this.location = location;
    }

    /**
     * For a page that has moved for good: search engines and browsers remember the new address, so there is no way back.
     *
     * <pre>{@code
     * @Get("/old")
     * public Redirect old() {
     *     return Redirect.permanent("/new");
     * }
     * }</pre>
     */
    public static Redirect permanent(String location) { return new Redirect(Status.PERMANENT_REDIRECT, "moved", location); }

    /**
     * A text for the page the browser goes to, which is gone when that page is loaded again:
     *
     * <pre>{@code
     * return new Redirect("/orders").once("saved", "Order 12 is saved");
     * }</pre>
     *
     * Any template or component shows it with {@code <p sm-if="once('saved')">{once('saved')}</p>}. What a page should show each time
     * is an attribute of its {@link View} instead. The browser carries the text, so it is short and no secret.
     */
    public Redirect once(String name, String text) {
        once.put(name, text);
        cookie = Once.encode(once);
        return this;
    }

    @Override public Map<String, String> headers() {
        if (cookie != null) {
            if (!Once.CURRENT.isBound()) throw new IllegalStateException("once() works in routes, and needs @Use(Pages.class)");
            Once.CURRENT.get().send(cookie);
        }
        return Map.of("Location", location);
    }
}
