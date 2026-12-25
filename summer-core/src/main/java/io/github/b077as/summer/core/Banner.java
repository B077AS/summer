package io.github.b077as.summer.core;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * What a program shows when it starts: the logo in a terminal, one line of the log anywhere else. {@code summer.banner} is
 * {@code auto}, {@code on} (the logo also where no terminal is recognised) or {@code off}; {@code summer.name} adds the
 * application's name; a {@code banner.txt} among its resources takes the place of the logo.
 */
final class Banner {
    /** What the place it is printed to can show. */
    enum Look { LINE, TEXT, COLOURS, ALL_COLOURS }

    private static final String BLOCKS = "█▀▄";
    private static final int NOTHING = -1, INK = -2, RED = 0, SHADE = 1, LIGHT = 2;
    private static final String[] EXACT = {"2;227;36;43", "2;168;18;26", "2;255;138;128"};
    private static final String[] OF_256 = {"5;160", "5;124", "5;210"};

    private static final String[] SUN = {
            "....X....",
            ".X.....X.",
            "...XXX...",
            "..XLXXX..",
            "X.XXXXS.X",
            "..XXXXS..",
            "...XSS...",
            ".X.....X.",
            "....X...."};
    private static final String[] NAME = {
            ".XXX.X..X.XXXX..XXXX...XX..X.XX",
            "X....X..X.X.X.X.X.X.X.X..X.XX..",
            ".XX..X..X.X.X.X.X.X.X.XXXX.X...",
            "...X.X..X.X.X.X.X.X.X.X....X...",
            "XXX...XXX.X.X.X.X.X.X..XXX.X..."};
    private static final int NAME_X = 13, NAME_Y = 2;

    private Banner() { }

    /** Prints it, or logs the one line. Whatever goes wrong with a banner, the application starts. */
    static void show(Settings settings, ClassLoader application, System.Logger log) {
        String wanted = settings.get("summer.banner", "auto").strip().toLowerCase(Locale.ROOT);
        if (wanted.equals("off")) return;
        if (!wanted.equals("on") && !wanted.equals("auto")) {
            throw new ConfigException(List.of("summer.banner: '" + wanted + "' is none of auto, on, off (" + settings.source("summer.banner") + ")"));
        }
        String name = settings.get("summer.name", "").strip(), version = version(), java = java();
        Look look = look(System.getenv(), System.getProperty("os.name"), System.out.charset(), wanted.equals("on") || Terminal.isWatched(), Terminal.isIntelliJ());
        if (look == Look.LINE) {
            log.log(System.Logger.Level.INFO, line(version, java, name));
            return;
        }
        String own = own(application);
        if (own == null) System.out.print(look == Look.TEXT ? text(version, java, name) : drawn(look, version, java, name));
        else if (System.out.charset().newEncoder().canEncode(own)) System.out.print(own);
        else log.log(System.Logger.Level.INFO, line(version, java, name));
        System.out.flush();
    }

    /** @param screen whether somebody is watching, and not a file or a log collector */
    static Look look(Map<String, String> env, String os, Charset charset, boolean screen, boolean intelliJ) {
        if (!screen) return Look.LINE;
        if (!charset.canEncode() || !charset.newEncoder().canEncode(BLOCKS)) return Look.TEXT;
        return switch (Terminal.colors(env, os, intelliJ)) {
            case NONE -> Look.TEXT;
            case SOME -> Look.COLOURS;
            case ALL -> Look.ALL_COLOURS;
        };
    }

    static String line(String version, String java, String name) {
        return "Summer " + version + " on Java " + java + (name.isEmpty() ? "" : ": " + name);
    }

    static String text(String version, String java, String name) {
        return """

                   \\  |  /
                 --  ( )  --   summer %s
                   /  |  \\     Java %s%s

                """.formatted(version, java, name.isEmpty() ? "" : "   " + name);
    }

    /** One character is one pixel wide and two high. */
    static String drawn(Look look, String version, String java, String name) {
        StringBuilder out = new StringBuilder("\n");
        for (int row = 0; row < 5; row++) {
            StringBuilder line = new StringBuilder("  ");
            int width = row < 4 ? NAME_X + NAME[0].length() : SUN[0].length();
            for (int x = 0; x < width; x++) {
                int top = pixel(x, 2 * row), bottom = pixel(x, 2 * row + 1);
                if (top == NOTHING && bottom == NOTHING) line.append(' ');
                else if (top == bottom) paint(line, foreground(look, top), "█");
                else if (bottom == NOTHING) paint(line, foreground(look, top), "▀");
                else if (top == NOTHING) paint(line, foreground(look, bottom), "▄");
                else paint(line, foreground(look, top) + ";48;" + colour(look, bottom), "▀");
            }
            if (row == 4) {
                line.append(" ".repeat(NAME_X - width));
                paint(line, "1;" + foreground(look, RED), version);
                line.append("   Java ").append(java);
                if (!name.isEmpty()) line.append("   ").append(name);
            }
            out.append(line.toString().stripTrailing()).append('\n');
        }
        return out.append('\n').toString();
    }

    private static int pixel(int x, int y) {
        if (x < SUN[0].length()) {
            if (y >= SUN.length) return NOTHING;
            return switch (SUN[y].charAt(x)) {
                case 'X' -> RED;
                case 'S' -> SHADE;
                case 'L' -> LIGHT;
                default -> NOTHING;
            };
        }
        int letterX = x - NAME_X, letterY = y - NAME_Y;
        return letterX >= 0 && letterY >= 0 && letterY < NAME.length && NAME[letterY].charAt(letterX) == 'X' ? INK : NOTHING;
    }

    /** The name has the terminal's own text colour, so that it is seen on a light one too. */
    private static String foreground(Look look, int pixel) { return pixel == INK ? "39" : "38;" + colour(look, pixel); }

    private static String colour(Look look, int pixel) { return (look == Look.ALL_COLOURS ? EXACT : OF_256)[pixel]; }

    private static void paint(StringBuilder out, String code, String text) {
        out.append("\u001b[").append(code).append('m').append(text).append("\u001b[0m");
    }

    /** The application's own banner, or null. */
    static String own(ClassLoader application) {
        try (InputStream in = application == null ? null : application.getResourceAsStream("banner.txt")) {
            if (in == null) return null;
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            if (text.startsWith("\uFEFF")) text = text.substring(1);
            return "\n" + text.stripTrailing() + "\n\n";
        } catch (IOException unreadable) {
            return null;
        }
    }

    /** Written by the build. Not asked of the package: in one jar with an application, that has the application's version. */
    static String version() {
        try (InputStream in = Banner.class.getResourceAsStream("version.properties")) {
            Properties p = new Properties();
            if (in != null) p.load(in);
            return p.getProperty("version", "");
        } catch (IOException unreadable) {
            return "";
        }
    }

    private static String java() {
        Runtime.Version v = Runtime.version();
        return v.feature() + "." + v.interim() + "." + v.update();
    }
}
