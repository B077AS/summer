package io.github.b077as.summer.web;

import io.github.b077as.summer.core.Caches;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/** Which {@link Site} the request at hand came to; empty for the main one. */
public final class CurrentSite {
    private static final ScopedValue<String> NAME = ScopedValue.newInstance();

    private static final ScopedValue<Set<String>> SHARED = ScopedValue.newInstance();

    private CurrentSite() { }

    /**
     * Whether this request's site lets scripts of `origin` call with cookies ({@code web.cors.credentials}). For security:
     * such a site may act for a logged-in user.
     */
    public static boolean sharesCredentials(String origin) { return SHARED.isBound() && SHARED.get().contains(origin); }

    static <T> T serving(String site, Set<String> shared, Callable<T> work) throws Exception {
        return ScopedValue.where(NAME, site).where(SHARED, shared).<T, Exception>call(work::call);
    }

    public static String current() {
        Caches.refuse("CurrentSite was asked for");
        return NAME.orElse("");
    }

    /** Runs {@code work} as part of a site: the router does this for requests, and security for what stays open. */
    public static <T> T in(String site, Callable<T> work) throws Exception {
        return ScopedValue.where(NAME, site).<T, Exception>call(work::call);
    }

    /** For the generated wiring: the {@code web.*} properties of one site, out of all of them. */
    public static Map<String, String> settings(Map<String, String> web, String site, String... all) {
        List<String> names = Arrays.asList(all);
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, String> own = new LinkedHashMap<>();
        web.forEach((key, value) -> {
            if (!key.startsWith("sites.")) {
                // one site's files and address are not another's
                if (site.isEmpty() || !key.startsWith("static.dir") && !key.equals("url")) out.put(key, value);
                return;
            }
            int dot = key.indexOf('.', 6);
            String name = dot < 0 ? "" : key.substring(6, dot);
            if (!names.contains(name)) throw new IllegalStateException("web." + key + ": there is no @Site(\"" + name + "\")");
            if (name.equals(site)) own.put(key.substring(dot + 1), value);
        });
        out.putAll(own);
        return out;
    }
}
