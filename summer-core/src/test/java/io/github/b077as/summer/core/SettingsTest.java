package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsTest {
    @TempDir Path dir;

    private Settings load(Map<String, String> env, String... args) throws IOException {
        return Settings.load(new ClassLoader(null) { }, dir, env, new Properties(), args, Map.of());
    }

    private void file(String name, String content) throws IOException {
        Files.writeString(dir.resolve(name), content);
    }

    @Test void keysMatchIgnoringCaseAndSeparators() throws IOException {
        file("application.properties", "app.rate-limit.windowSize=1\n");
        Settings s = load(Map.of());
        assertEquals("1", s.get("app.rate-limit.window-size").orElseThrow());
        assertEquals("2", load(Map.of("APP_RATELIMIT_WINDOWSIZE", "2")).get("app.rate-limit.window-size").orElseThrow());
        assertEquals("3", load(Map.of("APP_RATE_LIMIT_WINDOW_SIZE", "3")).get("app.rate-limit.window-size").orElseThrow());
        assertEquals("4", load(Map.of("APP_RATE_LIMIT_WINDOW_SIZE", "3"), "--app.rate-limit.window-size=4")
                .get("app.rate-limit.window-size").orElseThrow());
    }

    @Test void importsOverrideTheImportingFileAndCyclesEnd() throws IOException {
        file("application.properties", "a=base\nb=base\nsummer.config.import=more.properties\n");
        file("more.properties", "a=imported\nsummer.config.import=application.properties\n");
        Settings s = load(Map.of());
        assertEquals("imported", s.get("a").orElseThrow());
        assertEquals("base", s.get("b").orElseThrow());
    }

    /** PowerShell's {@code -Encoding utf8} writes one. */
    @Test void aByteOrderMarkIsNotPartOfTheFirstKey() throws IOException {
        file("application.properties", "\uFEFFa=1\nb=2\n");
        assertEquals("1", load(Map.of()).get("a").orElseThrow());
        file("application.properties", "\uFEFF");
        assertTrue(load(Map.of()).get("a").isEmpty());
        file("application.properties", "");
        assertTrue(load(Map.of()).get("a").isEmpty());
    }

    @Test void aListsDefaultThatCannotBeResolvedIsAProblemLikeAnyOther() throws IOException {
        Container c = new Container(load(Map.of()));
        assertEquals(List.of(), c.bind("app").list("hosts", Converters.STRING, "${nowhere}"));
        assertEquals(List.of("app.hosts: nothing defines ${nowhere} (default)"), assertThrows(ConfigException.class, c::checkConfig).problems());
    }

    @Test void aRequiredImportThatIsMissingFails() throws IOException {
        file("application.properties", "summer.config.import=nope.properties\n");
        assertTrue(assertThrows(ConfigException.class, () -> load(Map.of())).getMessage().contains("nope.properties"));
    }

    @Test void expansionIsBounded() throws IOException {
        StringBuilder bomb = new StringBuilder("k0=" + "x".repeat(100) + "\n");
        for (int i = 1; i < 12; i++) bomb.append('k').append(i).append('=').append(("${k" + (i - 1) + "}").repeat(10)).append('\n');
        file("application.properties", bomb.toString());
        Settings s = load(Map.of());
        assertThrows(Settings.Unresolved.class, () -> s.get("k11"));
    }

    @Test void convertersRefuseWhatTheyDoNotUnderstand() {
        assertEquals(Duration.ofMillis(250), Converters.DURATION.parse().apply("250ms"));
        assertEquals(Duration.ofSeconds(90), Converters.DURATION.parse().apply("PT1M30S"));
        assertThrows(RuntimeException.class, () -> Converters.DURATION.parse().apply("soon"));
        assertThrows(RuntimeException.class, () -> Converters.BOOLEAN.parse().apply("yes"));
        assertThrows(RuntimeException.class, () -> Converters.INT.parse().apply("3000000000"));
    }

    @Test void listsComeFromCommasOrIndexes() throws IOException {
        file("application.properties", "a=x, y\nb[0]=p\nb[1]=q\n");
        Container c = new Container(load(Map.of("C_0", "m", "C_1", "n")));
        Binder b = c.bind("");
        assertEquals(List.of("x", "y"), b.list("a", Converters.STRING, null));
        assertEquals(List.of("p", "q"), b.list("b", Converters.STRING, null));
        assertEquals(List.of("m", "n"), b.list("c", Converters.STRING, null));
        assertEquals(List.of(), b.list("d", Converters.STRING, null));
    }
}
