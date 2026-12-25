package io.github.b077as.summer.web;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The list of pages that search engines ask for. A route returns it:
 *
 * <pre>{@code
 * @Get("/sitemap.xml") Sitemap sitemap() {
 *     var pages = new Sitemap().add("/").add("/projects");
 *     docs.all().forEach(d -> pages.add(d.path(), d.updated()));
 *     return pages;
 * }
 * }</pre>
 *
 * The addresses begin with {@code web.url}. Only what is added is in it: a page that nobody was meant to find is not published
 * by accident. Say where it is in {@code static/robots.txt}: {@code Sitemap: https://example.com/sitemap.xml}.
 */
public final class Sitemap {
    /** What the format allows. */
    private static final int MOST = 50_000;

    private final Map<String, LocalDate> pages = new LinkedHashMap<>();

    /** An empty one. */
    public Sitemap() { }

    /** @param path a page of this site: {@code /projects} */
    public Sitemap add(String path) { return add(path, null); }

    /** @param updated when what the page says last changed; may be null */
    public Sitemap add(String path, LocalDate updated) {
        if (!path.startsWith("/")) throw new IllegalArgumentException("a page of the sitemap is a path of this site: /..., not " + path);
        pages.put(path, updated);
        if (pages.size() > MOST) throw new IllegalStateException("a sitemap holds " + MOST + " pages at most: answer with several, each at its own path");
        return this;
    }

    String xml(String base) {
        StringBuilder out = new StringBuilder(128 + pages.size() * 96)
                .append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n");
        pages.forEach((path, updated) -> {
            // what is left of an address after encoding: only & and ' mean something in XML
            out.append("<url><loc>").append(SiteUrl.of(base, path).replace("&", "&amp;").replace("'", "&apos;")).append("</loc>");
            if (updated != null) out.append("<lastmod>").append(updated).append("</lastmod>");
            out.append("</url>\n");
        });
        return out.append("</urlset>\n").toString();
    }
}
