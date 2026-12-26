package io.github.b077as.summer.core;

import io.github.b077as.summer.core.Banner.Look;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BannerTest {
    private static final Wiring EMPTY = container -> { };

    private static String withoutColours(String text) { return text.replaceAll("\u001b\\[[0-9;]*m", ""); }

    @Test void theSunAndTheName() {
        assertEquals("""

                   ▄  ▀  ▄
                    ▄▀██▄      ▄▀▀▀ █  █ █▀█▀▄ █▀█▀▄ ▄▀▀▄ █▄▀▀
                  ▀ █████ ▀     ▀▀▄ █  █ █ █ █ █ █ █ █▀▀▀ █
                   ▄ ▀▀▀ ▄     ▀▀▀   ▀▀▀ ▀ ▀ ▀ ▀ ▀ ▀  ▀▀▀ ▀
                      ▀        1.2.3   Java 25.0.5

                """, withoutColours(Banner.drawn(Look.ALL_COLOURS, "1.2.3", "25.0.5", "")));
    }

    /** Without gaps between the lines, whatever the font: every pixel is a background, three characters wide in the sun and two in the name. */
    @Test void inIntelliJ() {
        String banner = Banner.spaced("1.2.3", "25.0.5", "Notes");
        String pixels = banner.replaceAll("\u001b\\[48;2;227;36;43m( +)\u001b\\[0m", "<$1>").replaceAll("\u001b\\[48;[0-9;]*m( +)\u001b\\[0m", "[$1]");
        String[] lines = pixels.split("\n", -1);
        assertEquals(12, lines.length);
        assertEquals("  " + " ".repeat(12) + "<   >", lines[1]);
        assertEquals("        <   >[   ]<         >", lines[4].substring(0, 29), "the light on the sun is one pixel like the others");
        assertTrue(lines[2].contains("[      ]  [  ]    [  ]  "), "the tops of S and U: " + lines[2]);
        String[] plain = withoutColours(banner).split("\n", -1);
        assertEquals("1.2.3   Java 25.0.5   Notes", plain[8].substring(33), "below the name");
        assertEquals(95, plain[2].length(), "the logo stays narrow");
        assertFalse(banner.chars().anyMatch(c -> c > 0x7e), "no character that a font draws its own way");
        assertTrue(Banner.spaced("1", "25", "").contains("Java 25\n"));
    }

    @Test void theNameOfTheApplicationOnlyWhereThereIsOne() {
        assertTrue(withoutColours(Banner.drawn(Look.COLOURS, "1", "25", "Notes")).contains("1   Java 25   Notes\n"));
        assertTrue(Banner.text("1", "25", "Notes").contains("Java 25   Notes\n"));
        assertTrue(Banner.text("1", "25", "").contains("Java 25\n"));
        assertEquals("Summer 1 on Java 25", Banner.line("1", "25", ""));
        assertEquals("Summer 1 on Java 25: Notes", Banner.line("1", "25", "Notes"));
    }

    private static Look look(String os, Charset charset, String... env) {
        Map<String, String> all = new java.util.HashMap<>();
        for (int i = 0; i < env.length; i += 2) all.put(env[i], env[i + 1]);
        return Banner.look(all, os, charset, true, false);
    }

    @Test void eachTerminalGetsWhatItCanShow() {
        Charset utf8 = StandardCharsets.UTF_8;
        assertEquals(Look.ALL_COLOURS, look("Windows 11", Charset.forName("IBM850"), "WT_SESSION", "x"));
        assertEquals(Look.ALL_COLOURS, look("Linux", utf8, "TERM", "xterm-256color", "COLORTERM", "truecolor"));
        assertEquals(Look.COLOURS, look("Linux", utf8, "TERM", "xterm-256color"));
        assertEquals(Look.COLOURS, look("Mac OS X", utf8, "TERM", "xterm-256color"));
        assertEquals(Look.TEXT, look("Windows 10", Charset.forName("IBM850")), "the old console prints the codes");
        assertEquals(Look.TEXT, look("Windows 11", Charset.forName("windows-1252"), "WT_SESSION", "x"), "no block characters");
        assertEquals(Look.TEXT, look("Linux", StandardCharsets.US_ASCII, "TERM", "xterm"));
        assertEquals(Look.TEXT, look("Linux", utf8, "TERM", "dumb"));
        assertEquals(Look.TEXT, look("Linux", utf8, "TERM", "xterm", "COLORTERM", "truecolor", "NO_COLOR", "1"));
        assertEquals(Look.LINE, Banner.look(Map.of("WT_SESSION", "x"), "Windows 11", utf8, false, false));
        assertEquals(Look.SPACED, Banner.look(Map.of(), "Windows 11", utf8, true, true), "IntelliJ");
        assertEquals(Look.SPACED, Banner.look(Map.of(), "Windows 11", Charset.forName("windows-1252"), true, true), "there it needs no block characters");
        assertEquals(Look.TEXT, Banner.look(Map.of("NO_COLOR", "1"), "Windows 11", utf8, true, true));
    }

    @Test void aBannerOfTheApplicationsOwn(@TempDir Path tmp) throws Exception {
        try (URLClassLoader none = new URLClassLoader(new URL[]{tmp.toUri().toURL()}, null)) {
            assertNull(Banner.own(none));
            Files.writeString(tmp.resolve("banner.txt"), "\uFEFFMine █\r\n\r\n");
            assertEquals("\nMine █\n\n", Banner.own(none));
        }
    }

    @Test void theBuildWritesTheVersion() { assertTrue(Banner.version().matches("\\d+\\.\\d+.*"), Banner.version()); }

    private static String printed(Runnable work) {
        PrintStream before = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            work.run();
        } finally {
            System.setOut(before);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test void onlyAProgramShowsIt() {
        assertTrue(printed(() -> Summer.run(EMPTY, "--summer.banner=on", "--summer.name=Notes").close()).contains("   Notes\n"));
        assertEquals("", printed(() -> Summer.run(EMPTY, "--summer.banner=off").close()));
        assertEquals("", printed(() -> Summer.builder(EMPTY).args("--summer.banner=on").start().close()), "a test does not");
        assertThrows(ConfigException.class, () -> Summer.run(EMPTY, "--summer.banner=of"));
    }
}
