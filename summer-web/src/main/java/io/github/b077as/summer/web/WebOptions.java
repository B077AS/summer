package io.github.b077as.summer.web;

import io.github.b077as.summer.core.Converters;
import io.github.b077as.summer.http.CidrSet;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** The {@code web.*} properties. A key nobody reads is a typing mistake, so it stops the start. */
record WebOptions(Set<String> origins, String corsMethods, String corsHeaders, boolean credentials, long corsMaxAge,
                  boolean compression, int compressionMinSize, Path staticDirectory, String staticFolder, boolean staticDefault,
                  String staticCache, boolean spa, List<String> immutable,
                  CidrSet trustedProxies, int maxFormParts, Spool.Disk uploads, String url) {

    private static final String INSIDE = "classpath:";
    private static final Pattern FOLDER = Pattern.compile("static(/[A-Za-z0-9_-][A-Za-z0-9._-]*)*");

    static WebOptions of(Map<String, String> settings) {
        Map<String, String> left = new HashMap<>();
        settings.forEach((key, value) -> left.put(plain(key), value));   // cache-control, cacheControl: one key
        Set<String> origins = Set.copyOf(list(left, "cors.origins", ""));
        String methods = String.join(", ", list(left, "cors.methods", "GET,POST,PUT,PATCH,DELETE"));
        String headers = String.join(", ", list(left, "cors.headers", "Content-Type,Authorization"));
        boolean credentials = flag(left, "cors.credentials");
        long maxAge = number(left, "cors.max-age", 600);
        boolean compression = flag(left, "compression.enabled");
        int minSize = (int) number(left, "compression.min-size", 1024);
        String directory = left.remove("static.dir");
        boolean unsaid = directory == null;   // empty is an answer: serve nothing
        String cache = Objects.requireNonNullElse(left.remove(plain("static.cache-control")), "no-cache");
        boolean spa = flag(left, "spa");
        boolean unnamed = !left.containsKey(plain("static.immutable"));
        List<String> immutable = folders(list(left, "static.immutable", ""));
        if (spa && unnamed) immutable = List.of("assets/");   // where Vite puts what it numbers
        CidrSet trusted = CidrSet.of(list(left, "forwarded.trusted", "").toArray(String[]::new));
        int parts = (int) number(left, "multipart.max-parts", 100);
        String uploads = left.remove("upload.dir");
        Spool.Disk disk = new Spool.Disk(uploads == null || uploads.isBlank() ? null : Path.of(uploads.strip()), size(left, "upload.max-total", "10GB"));
        String url = left.remove("url");
        if (!left.isEmpty()) throw new IllegalStateException("unknown properties: web." + String.join(", web.", left.keySet()));
        if (credentials && origins.contains("*")) {
            throw new IllegalStateException("web.cors.credentials needs web.cors.origins to name each origin, not *");
        }
        directory = directory == null || directory.isBlank() ? null : directory.strip();
        String folder = null;
        if (directory != null && directory.startsWith(INSIDE)) {
            folder = directory.substring(INSIDE.length()).replaceAll("^/|/$", "");
            directory = null;
            if (!FOLDER.matcher(folder).matches()) {   // anywhere else are templates, settings and classes
                throw new IllegalStateException("web.static.dir: files inside the application are served from src/main/resources/static or a "
                        + "folder in it, such as classpath:static or classpath:static/blog, not from " + INSIDE + folder);
            }
        }
        return new WebOptions(origins, methods, headers, credentials, maxAge, compression, minSize,
                directory == null ? null : Path.of(directory), folder, unsaid, cache, spa, immutable, trusted, parts, disk,
                url == null || url.isBlank() ? null : SiteUrl.base("web.url", url));
    }

    /** `/assets/**` as the start of a file's name, `assets/`. */
    private static List<String> folders(List<String> patterns) {
        return patterns.stream().map(pattern -> {
            if (!pattern.startsWith("/") || !pattern.endsWith("/**") || pattern.indexOf('*') != pattern.length() - 2) {
                throw new IllegalStateException("web.static.immutable names folders, such as /assets/**, not " + pattern);
            }
            return pattern.substring(1, pattern.length() - 2);
        }).toList();
    }

    private static String plain(String key) {
        return key.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
    }

    private static List<String> list(Map<String, String> left, String key, String otherwise) {
        String text = Objects.requireNonNullElse(left.remove(plain(key)), otherwise);
        List<String> out = new ArrayList<>(Arrays.asList(text.split(",")));
        out.replaceAll(String::strip);
        out.removeIf(String::isEmpty);
        return out;
    }

    private static boolean flag(Map<String, String> left, String key) {
        String text = left.remove(plain(key));
        if (text == null || text.equalsIgnoreCase("false")) return false;
        if (text.equalsIgnoreCase("true")) return true;
        throw new IllegalStateException("web." + key + " is true or false, not " + text);
    }

    private static long size(Map<String, String> left, String key, String otherwise) {
        String text = left.getOrDefault(plain(key), otherwise);
        left.remove(plain(key));
        try {
            return Converters.SIZE.parse().apply(text);
        } catch (RuntimeException e) {
            throw new IllegalStateException("web." + key + " is " + Converters.SIZE.expected() + ", not " + text);
        }
    }

    private static long number(Map<String, String> left, String key, long otherwise) {
        String text = left.remove(plain(key));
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
