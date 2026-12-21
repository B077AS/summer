package io.github.b077as.summer.web;

import java.util.Locale;

/** The {@code q} values of an {@code Accept} or {@code Accept-Encoding} header. */
final class Accept {
    private Accept() { }

    /** The quality given to exactly this token, or -1 if the header does not list it. */
    static double quality(String header, String token) {
        for (String entry : header.split(",")) {
            String[] parts = entry.split(";");
            if (!parts[0].strip().equalsIgnoreCase(token)) continue;
            for (int i = 1; i < parts.length; i++) {
                String parameter = parts[i].strip().toLowerCase(Locale.ROOT);
                if (!parameter.startsWith("q=")) continue;
                try {
                    return Double.parseDouble(parameter.substring(2));
                } catch (NumberFormatException e) {
                    return 0;
                }
            }
            return 1;
        }
        return -1;
    }
}
