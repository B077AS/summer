package io.github.b077as.summer.docs;

import io.github.b077as.json.Json77;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reference has every setting that the code reads, with the default the code has. */
class SettingsTest {
    private static final Pattern ROW = Pattern.compile("(?m)^\\| `([a-z0-9]+\\.[a-z0-9.<>-]+)` \\| (.+?) \\| .+ \\|$");
    /** What a default says when it is not a value: worked out at the start, or one that only the engine knows. */
    private static final Pattern IN_WORDS = Pattern.compile("[^`]+");

    /** A setting and its default as the code has it; {@code null} where the code does not say it next to the name. */
    private static Map<String, String> read() throws IOException {
        Map<String, String> out = new TreeMap<>();
        for (String module : List.of("data", "mail", "monitor", "openapi", "pages", "redis", "scheduler", "security", "web", "starter")) {
            try (var files = Files.walk(Path.of("../summer-" + module + "/src/main/java"))) {
                for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                    // not what stands in a comment
                    String code = Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", "");
                    find(code, "@Config\\(\"([a-z0-9]+\\.[^\"]+)\"\\) @Default\\(\"([^\"]*)\"\\)", out);
                    find(code, "@Config\\(\"([a-z0-9]+\\.[^\"]+)\"\\)()(?! @Default)", out);
                }
            }
        }
        out.replace("db.url", "required");
        out.replace("redis.url", "required");
        out.remove("db.pools");
        out.put("db.pools.<name>", "");
        find(source("security/Stores"), "KEY = \"([^\"]+)()\"", out);
        out.replace("security.store", "memory");
        find(source("scheduler/Jobs"), "(?:setting|positive|duration)\\(\"(scheduler\\.[a-z-]+)\", \"?([^\",]+)", out);
        find(source("scheduler/Jobs"), "\"(scheduler\\.jobs\\.)\" \\+ name \\+ \"(\\.[a-z]+)\"", out);
        for (String key : List.copyOf(out.keySet())) if (key.endsWith(".")) out.remove(key);
        out.put("scheduler.jobs.<name>.schedule", null);
        out.put("scheduler.jobs.<name>.enabled", "true");
        record("ServerSettings\\(", "server.", out);
        record("record Tls\\(", "server.tls.", out);
        record("record Listen\\(", "server.sites.<name>.", out);
        Map<String, String> web = new TreeMap<>();
        find(source("web/WebOptions"), "\\(left, \"([^\"]+)\"(?:, \"?([^\")]*)\"?)?\\)", web);
        find(source("web/WebOptions"), "left\\.remove\\((?:plain\\()?\"([^\"]+)()\"", web);
        web.forEach((key, value) -> out.put("web." + key, value));
        out.put("web.sites.<name>.url", "");
        for (String name : List.of("Banner", "Settings", "Container")) find(source("core/" + name), "(?:get|norm|when)\\(\"(summer\\.[^\"]+)\"(?:, \"([^\"]*)\")?", out);
        Map<String, String> events = new TreeMap<>();
        find(source("core/Container"), "shared\\.value\\(\"([^\"]+)\", Converters\\.[A-Z]+, \"([^\"]*)\"", events);
        events.forEach((key, value) -> out.put("events." + key, value));
        Map<String, String> cache = new TreeMap<>();
        find(source("core/Container"), "kept\\.value\\(\"([^\"]+)\", Converters\\.[A-Z]+, \"([^\"]*)\"", cache);
        cache.forEach((key, value) -> out.put("cache." + key, value));
        find(Files.readString(Path.of("../summer-web/src/main/java/io/github/b077as/summer/stomp/Stomp.java")), "get\\(\"(stomp\\.[^\"]+)\", \"([^\"]*)\"", out);
        find(source("starter/RequestLog"), "get\\(\"(summer\\.[^\"]+)\", \"([^\"]*)\"", out);
        find(source("starter/log/LogPalette"), "get\\(\"(log\\.[a-z]+)\", \"([^\"]*)\"", out);
        var colors = Pattern.compile("(?s) DEFAULTS =(.*?)\\);").matcher(source("starter/log/LogPalette"));
        assertTrue(colors.find());
        find(colors.group(1), "\"([a-z]+)\", \"([a-z-]+)\"", web = new TreeMap<>());
        web.forEach((part, color) -> out.put("log.colors." + part, color));
        return out;
    }

    private static String source(String file) throws IOException {
        String module = file.startsWith("starter/") ? "starter" : file.substring(0, file.indexOf('/'));
        return Files.readString(Path.of("../summer-" + module + "/src/main/java/io/github/b077as/summer/" + file + ".java")).replaceAll("(?s)/\\*.*?\\*/", "");
    }

    private static void find(String code, String pattern, Map<String, String> into) {
        Pattern.compile(pattern).matcher(code).results().forEach(m -> into.merge(m.group(1), m.group(2) == null ? "" : m.group(2), (a, b) -> a.isEmpty() ? b : a));
    }

    /** The components of a record of settings: {@code maxBodyBytes} is {@code max-body-bytes}. */
    private static void record(String start, String prefix, Map<String, String> into) throws IOException {
        String code = source("starter/ServerSettings");
        int from = Pattern.compile(start).matcher(code).results().findFirst().orElseThrow().end();
        String parts = code.substring(from, code.indexOf("{", from));
        Pattern.compile("(?:@Default\\(\"([^\"]*)\"\\) )?[\\w.]+(?:<[^>]+>)? (\\w+)(?=[,)])").matcher(parts.replaceAll("\\s+", " ")).results().forEach(m -> {
            String name = m.group(2).replaceAll("([A-Z])", "-$1").toLowerCase(java.util.Locale.ROOT);
            if (!name.equals("tls") && !name.equals("sites")) into.put(prefix + name, m.group(1));
        });
    }

    private static Map<String, String> written() throws IOException {
        Map<String, String> out = new TreeMap<>();
        ROW.matcher(Files.readString(Path.of("pages/reference/settings.md")).replace("\r\n", "\n")).results().forEach(m -> {
            assertTrue(out.put(m.group(1), m.group(2)) == null, m.group(1) + " is there twice");
        });
        return out;
    }

    @Test
    void everySettingIsInTheReference() throws IOException {
        Map<String, String> code = read();
        Map<String, String> page = written();
        assertTrue(code.size() > 150, code.toString());
        List<String> wrong = new ArrayList<>();
        code.forEach((key, value) -> {
            String said = page.get(key);
            if (said == null) wrong.add(key + " is missing");
            else if (value != null && !IN_WORDS.matcher(said).matches() && !said.equals("`" + value + "`") && !value.isEmpty()) wrong.add(key + ": the default is " + value + ", not " + said);
            // mail.security depends on the port, the web options are read in a way of their own; what is empty under server.* stands in the engine
            else if ("".equals(value) && said.startsWith("`") && !said.equals("`false`") && !Set.of("mail.security", "web.static.cache-control").contains(key) && !key.startsWith("server.")) wrong.add(key + " has no default, not " + said);
            else if (value != null && !value.isEmpty() && !value.equals("0") && said.equals("none")) wrong.add(key + ": the default is " + value);
        });
        Set<String> extra = new HashSet<>(page.keySet());
        extra.removeAll(code.keySet());
        extra.removeIf(key -> key.startsWith("json77."));
        extra.forEach(key -> wrong.add(key + " is on the page, and nothing reads it"));
        assertEquals("", wrong.stream().sorted().collect(Collectors.joining("\n")));
    }

    /** These belong to json77, which refuses a name or a value it does not know. */
    @Test
    void json77KnowsItsOwn() throws IOException {
        Map<String, String> mine = new TreeMap<>();
        written().forEach((key, value) -> {
            if (key.startsWith("json77.")) mine.put(key.substring(7), value.replace("`", ""));
        });
        assertEquals(27, mine.size(), mine.keySet().toString());
        Json77.builder().settings(mine).build();
    }

    /** The limits stand in the engine and not next to their names. */
    @Test
    void theLimitsAreThoseOfTheEngine() throws IOException {
        Map<String, String> page = written();
        List<String> wrong = new ArrayList<>();
        int compared = 0;
        String engine = Files.readString(Path.of("../summer-http/src/main/java/io/github/b077as/summer/http/ServerConfig.java"));
        for (var m : Pattern.compile("private (?:int|long|Duration) (\\w+) = ([^;]+);").matcher(engine).results().toList()) {
            String key = "server." + m.group(1).replaceAll("([A-Z])", "-$1").toLowerCase(java.util.Locale.ROOT);
            String said = page.get(key);
            if (said == null) wrong.add(key + " is missing");
            if (said == null || !said.startsWith("`")) continue;
            compared++;
            String value = m.group(2).replace("_", "");
            if (value.startsWith("Duration.ofSeconds(")) value = value.replaceAll("\\D", "") + "s";
            else value = String.valueOf(Stream.of(value.split("\\*")).mapToLong(n -> Long.parseLong(n.strip())).reduce(1, (x, y) -> x * y));
            if (!said.equals("`" + value + "`")) wrong.add(key + " is " + value + ", not " + said);
        }
        assertTrue(compared >= 15, compared + " compared");
        assertEquals("", String.join("\n", wrong));
    }
}
