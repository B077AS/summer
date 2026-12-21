package io.github.b077as.summer.web;

import io.github.b077as.summer.http.Response;

import java.time.Duration;
import java.util.Objects;

/**
 * A cookie to send. Safe unless told otherwise: {@code Path=/; Secure; HttpOnly; SameSite=Lax}.
 *
 * <pre>{@code SetCookie.of("sid", token).maxAge(Duration.ofHours(1)).addTo(response); }</pre>
 */
public final class SetCookie {
    public enum SameSite { STRICT, LAX, NONE }

    private final String name;
    private final String value;
    private String path = "/";
    private String domain;
    private Duration maxAge;
    private boolean secure = true;
    private boolean httpOnly = true;
    private SameSite sameSite = SameSite.LAX;

    private SetCookie(String name, String value) {
        this.name = name;
        this.value = value;
    }

    public static SetCookie of(String name, String value) {
        if (name.isEmpty() || !name.chars().allMatch(c -> c > 0x20 && c < 0x7f && "()<>@,;:\\\"/[]?={}".indexOf(c) < 0)) {
            throw new IllegalArgumentException("not a cookie name: " + name);
        }
        if (!value.chars().allMatch(c -> c > 0x20 && c < 0x7f && c != '"' && c != ',' && c != ';' && c != '\\')) {
            throw new IllegalArgumentException("a cookie value cannot hold spaces, quotes, commas, semicolons or backslashes: encode it");
        }
        return new SetCookie(name, value);
    }

    /** Tells the browser to forget the cookie. */
    public static SetCookie expired(String name) { return of(name, "").maxAge(Duration.ZERO); }

    private static String attribute(String text) {
        if (!text.chars().allMatch(c -> c >= 0x20 && c < 0x7f && c != ';')) throw new IllegalArgumentException("illegal cookie attribute: " + text);
        return text;
    }

    public SetCookie path(String path) { this.path = attribute(path); return this; }

    public SetCookie domain(String domain) { this.domain = attribute(domain); return this; }

    public SetCookie maxAge(Duration maxAge) { this.maxAge = Objects.requireNonNull(maxAge); return this; }

    public SetCookie sameSite(SameSite sameSite) { this.sameSite = Objects.requireNonNull(sameSite); return this; }

    /** Also sent over plain HTTP: for local development only. */
    public SetCookie insecure() { this.secure = false; return this; }

    public SetCookie readableByScript() { this.httpOnly = false; return this; }

    public void addTo(Response response) { response.header("Set-Cookie", toString()); }

    @Override public String toString() {
        if (sameSite == SameSite.NONE && !secure) throw new IllegalStateException("SameSite=None needs Secure");
        StringBuilder out = new StringBuilder(name).append('=').append(value).append("; Path=").append(path);
        if (domain != null) out.append("; Domain=").append(domain);
        if (maxAge != null) out.append("; Max-Age=").append(maxAge.toSeconds());
        if (secure) out.append("; Secure");
        if (httpOnly) out.append("; HttpOnly");
        String mode = switch (sameSite) { case STRICT -> "Strict"; case LAX -> "Lax"; case NONE -> "None"; };
        return out.append("; SameSite=").append(mode).toString();
    }
}
