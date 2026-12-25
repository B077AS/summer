package io.github.b077as.summer.starter.log;

import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.core.Terminal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The colors of the log, by level. {@code log.colors} is {@code auto} (in a terminal), {@code on} or {@code off};
 * {@code log.colors.info=green} changes one. Knows nothing of Logback, which need not be there.
 */
public final class LogPalette {
    static final Map<String, String> DEFAULTS =
            Map.of("error", "red", "warn", "yellow", "info", "bright-blue", "debug", "green", "trace", "magenta", "logger", "cyan");
    private static final List<String> COLORS = List.of("black", "red", "green", "yellow", "blue", "magenta", "cyan", "white");

    /** The code of each part, empty where there are no colors. Null until the first line. */
    private static volatile Map<String, String> codes;

    private LogPalette() { }

    /** The terminal's code for {@code error}, {@code warn}, {@code info}, {@code debug}, {@code trace} or {@code logger}, or null. */
    static String code(String part) {
        Map<String, String> now = codes;
        if (now == null) codes = now = Terminal.hasColors() ? codes(DEFAULTS, new ArrayList<>()) : Map.of();
        return now.get(part);
    }

    public static void use(Settings settings) {
        List<String> problems = new ArrayList<>();
        Map<String, String> wanted = new HashMap<>();
        DEFAULTS.forEach((part, color) -> wanted.put(part, settings.get("log.colors." + part, color)));
        for (String part : settings.under("log.colors").keySet()) {
            if (!DEFAULTS.containsKey(part)) problems.add("log.colors." + part + ": there are only error, warn, info, debug, trace and logger");
        }
        Map<String, String> all = codes(wanted, problems);
        boolean on = switch (settings.get("log.colors", "auto").strip().toLowerCase(Locale.ROOT)) {
            case "auto" -> Terminal.hasColors();
            case "on" -> true;
            case "off" -> false;
            default -> {
                problems.add("log.colors is none of auto, on, off (" + settings.source("log.colors") + ")");
                yield false;
            }
        };
        if (!problems.isEmpty()) throw new ConfigException(problems);
        codes = on ? all : Map.of();
    }

    private static Map<String, String> codes(Map<String, String> wanted, List<String> problems) {
        Map<String, String> out = new HashMap<>();
        wanted.forEach((part, text) -> {
            String color = text.strip().toLowerCase(Locale.ROOT);
            if (color.equals("none")) return;
            String bold = "";
            if (color.startsWith("bold ")) {
                bold = "1;";
                color = color.substring(5).strip();
            }
            boolean bright = color.startsWith("bright-");
            int n = COLORS.indexOf(bright ? color.substring(7) : color);
            if (n < 0) problems.add("log.colors." + part + " is not a color: none, or one of " + String.join(", ", COLORS) + ", also as 'bright-red', 'bold red'");
            else out.put(part, bold + (n + (bright ? 90 : 30)));
        });
        return Map.copyOf(out);
    }
}
