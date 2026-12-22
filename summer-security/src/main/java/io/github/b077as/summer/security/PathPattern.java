package io.github.b077as.summer.security;

/** A pattern over decoded path segments. */
record PathPattern(String text, String[] segments, boolean rest) {
    PathPattern(String text) {
        this(text, parse(text), text.endsWith("/**"));
    }

    private static String[] parse(String text) {
        if (!text.startsWith("/")) throw new IllegalArgumentException("a path pattern starts with /: " + text);
        String body = text.endsWith("/**") ? text.substring(0, text.length() - 3) : text;
        if (body.isEmpty()) return new String[0];
        String[] parts = body.substring(1).split("/", -1);
        for (String part : parts) {
            if (part.equals(".") || part.equals("..") || part.indexOf('%') >= 0 || part.indexOf('?') >= 0
                    || (part.indexOf('*') >= 0 && !part.equals("*"))) {
                throw new IllegalArgumentException("in a path pattern a segment is plain text or *, and ** only ends it: " + text);
            }
        }
        return parts;
    }

    boolean matches(String[] path) {
        if (rest ? path.length < segments.length : path.length != segments.length) return false;
        for (int i = 0; i < segments.length; i++) {
            if (segments[i].equals("*") ? path[i].isEmpty() : !segments[i].equals(path[i])) return false;
        }
        return true;
    }

    /** How much of what a route template ({@code /a/{id}}) can receive this matches. */
    Overlap overlap(String[] template) {
        if (rest ? template.length < segments.length : template.length != segments.length) return Overlap.NONE;
        Overlap result = Overlap.ALL;
        for (int i = 0; i < segments.length; i++) {
            boolean variable = template[i].startsWith("{");
            if (segments[i].equals("*")) {
                if (!variable && template[i].isEmpty()) return Overlap.NONE;
            } else if (variable) {
                result = Overlap.SOME;
            } else if (!segments[i].equals(template[i])) {
                return Overlap.NONE;
            }
        }
        return result;
    }

    enum Overlap { NONE, SOME, ALL }

    @Override public String toString() { return text; }
}
