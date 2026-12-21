package io.github.b077as.summer.web;

import io.github.b077as.summer.http.CidrSet;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The {@code web.*} properties. A key nobody reads is a typing mistake, so it stops the start. */
record WebOptions(Set<String> origins, String corsMethods, String corsHeaders, boolean credentials, long corsMaxAge,
                  boolean compression, int compressionMinSize, Path staticDirectory, String staticCache,
                  CidrSet trustedProxies, int maxFormParts) {

    static WebOptions of(Map<String, String> settings) {
        Map<String, String> left = new HashMap<>(settings);
        Set<String> origins = Set.copyOf(list(left, "cors.origins", ""));
        String methods = String.join(", ", list(left, "cors.methods", "GET,POST,PUT,PATCH,DELETE"));
        String headers = String.join(", ", list(left, "cors.headers", "Content-Type,Authorization"));
        boolean credentials = flag(left, "cors.credentials");
        long maxAge = number(left, "cors.max-age", 600);
        boolean compression = flag(left, "compression.enabled");
        int minSize = (int) number(left, "compression.min-size", 1024);
        String directory = left.remove("static.dir");
        String cache = left.getOrDefault("static.cache-control", "no-cache");
        left.remove("static.cache-control");
        CidrSet trusted = CidrSet.of(list(left, "forwarded.trusted", "").toArray(String[]::new));
        int parts = (int) number(left, "multipart.max-parts", 100);
        if (!left.isEmpty()) throw new IllegalStateException("unknown properties: web." + String.join(", web.", left.keySet()));
        if (credentials && origins.contains("*")) {
            throw new IllegalStateException("web.cors.credentials needs web.cors.origins to name each origin, not *");
        }
        return new WebOptions(origins, methods, headers, credentials, maxAge, compression, minSize,
                directory == null || directory.isBlank() ? null : Path.of(directory.strip()), cache, trusted, parts);
    }

    private static List<String> list(Map<String, String> left, String key, String otherwise) {
        String text = left.containsKey(key) ? left.remove(key) : otherwise;
        List<String> out = new ArrayList<>(Arrays.asList(text.split(",")));
        out.replaceAll(String::strip);
        out.removeIf(String::isEmpty);
        return out;
    }

    private static boolean flag(Map<String, String> left, String key) {
        String text = left.remove(key);
        if (text == null || text.equalsIgnoreCase("false")) return false;
        if (text.equalsIgnoreCase("true")) return true;
        throw new IllegalStateException("web." + key + " is true or false, not " + text);
    }

    private static long number(Map<String, String> left, String key, long otherwise) {
        String text = left.remove(key);
        if (text == null) return otherwise;
        try {
            long value = Long.parseLong(text.strip());
            if (value >= 0 && value <= Integer.MAX_VALUE) return value;
        } catch (NumberFormatException e) {
            // reported below
        }
        throw new IllegalStateException("web." + key + " is not a usable number: " + text);
    }
}
