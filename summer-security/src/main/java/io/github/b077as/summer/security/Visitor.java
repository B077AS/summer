package io.github.b077as.summer.security;

import io.github.b077as.summer.http.Request;

import java.util.regex.Pattern;

/** Whom a login page is for, and where they go afterwards. */
final class Visitor {
    /** A path on this site: not {@code //host}, and nothing a browser would read as that. */
    static final Pattern LOCAL = Pattern.compile("/(?![/\\\\])[\\x21-\\x5b\\x5d-\\x7e]*");

    private Visitor() { }

    /** A person with a browser. A window over the page ({@code sm-modal}) does not say so in its {@code Accept}. */
    static boolean wantsPage(Request request) {
        String accept = request.headers().first("Accept");
        return accept != null && accept.contains("text/html") || request.headers().first("Summer-Modal") != null;
    }

    /**
     * Where to go back to after the login. A script asks for a part of a page, which is no place to go to: then it is the page
     * the visitor sees. With {@code hx-boost} they were on their way to what was asked for, as with any link.
     */
    static String comesBackTo(Request request) {
        boolean script = request.headers().first("Summer-Modal") != null
                || request.headers().first("HX-Request") != null && request.headers().first("HX-Boosted") == null;
        String page = script ? path(request.headers().first("HX-Current-URL")) : null;
        return page == null ? request.target() : page;
    }

    /** Path and query of an address, or null: the host is never looked at, and never used. */
    private static String path(String url) {
        int host = url == null ? -1 : url.indexOf("://");
        int start = host < 0 ? -1 : url.indexOf('/', host + 3);
        if (start < 0) return null;
        int end = url.indexOf('#', start);
        String path = url.substring(start, end < 0 ? url.length() : end);
        return LOCAL.matcher(path).matches() ? path : null;
    }
}
