package io.github.b077as.summer.web;

import java.time.Duration;
import java.util.List;

/**
 * What a route says about who may call it. The wiring writes it from the annotations of {@code summer-security}; a
 * {@link Guard} enforces it.
 *
 * @param open       the route needs no login of its own
 * @param login      the route needs a logged-in caller
 * @param roles      if not empty, the caller needs one of these
 * @param permission if not empty, the caller needs this one
 * @param limit      how often the route may be called, or null
 */
public record Access(boolean open, boolean login, List<String> roles, String permission, Limit limit) {
    /** At most {@code max} calls at once, refilled evenly over {@code per}; {@code route} is what they are counted under. */
    public record Limit(String route, int max, Duration per) { }

    /** Nothing said: the application's default applies. */
    public static final Access UNSAID = new Access(false, false, List.of(), "");
    /** Open to anyone. */
    public static final Access PUBLIC = new Access(true, false, List.of(), "");

    /** Without a limit. */
    public Access(boolean open, boolean login, List<String> roles, String permission) {
        this(open, login, roles, permission, null);
    }

    public Access {
        roles = List.copyOf(roles);
        if (open && (login || !roles.isEmpty() || !permission.isEmpty())) {
            throw new IllegalArgumentException("a route cannot be both open and restricted");
        }
    }

    /** This, called at most {@code max} times in {@code millis}. */
    public Access limited(String route, int max, long millis) {
        return new Access(open, login, roles, permission, new Limit(route, max, Duration.ofMillis(millis)));
    }

    /** For logged-in callers holding {@code permission} (empty: any) and one of {@code roles} (none: any). */
    public static Access allow(String permission, String... roles) {
        return new Access(false, true, List.of(roles), permission);
    }
}
