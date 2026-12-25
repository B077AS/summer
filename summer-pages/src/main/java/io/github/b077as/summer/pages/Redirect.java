package io.github.b077as.summer.pages;

import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.Map;

/**
 * {@code throw new Redirect("/orders")}: sends the browser to another page of this application, from a route, a modal or an
 * htmx request. A route may also return it. Only paths of this application are accepted, so a value taken from a request cannot
 * send a user elsewhere.
 */
public final class Redirect extends HttpError {
    private static final long serialVersionUID = 1L;
    private final String location;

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
     * {@code @Get("/old") Redirect old() { return Redirect.permanent("/new"); }}
     */
    public static Redirect permanent(String location) { return new Redirect(Status.PERMANENT_REDIRECT, "moved", location); }

    @Override public Map<String, String> headers() { return Map.of("Location", location); }
}
