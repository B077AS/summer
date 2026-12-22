package io.github.b077as.summer.pages;

import io.github.b077as.summer.http.Status;
import io.github.b077as.summer.web.HttpError;

import java.util.Map;

/**
 * {@code throw new Redirect("/orders")}: sends the browser to another page of this application, from a route, a modal or an
 * htmx request. Only paths of this application are accepted, so a value taken from a request cannot send a user elsewhere.
 */
public final class Redirect extends HttpError {
    private static final long serialVersionUID = 1L;
    private final String location;

    public Redirect(String location) {
        super(Status.SEE_OTHER, "see other");
        if (!location.startsWith("/") || location.startsWith("//") || location.chars().anyMatch(c -> c <= 0x20 || c == '\\' || c >= 0x7f)) {
            throw new IllegalArgumentException("a redirect goes to a path of this application: /...");
        }
        this.location = location;
    }

    @Override public Map<String, String> headers() { return Map.of("Location", location); }
}
