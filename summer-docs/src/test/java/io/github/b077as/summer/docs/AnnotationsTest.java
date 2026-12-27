package io.github.b077as.summer.docs;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.annotation.Repeatable;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The reference has every annotation of Summer, with every value it takes and the default the code has. */
class AnnotationsTest {
    private static final Pattern DECLARED = Pattern.compile("(?m)^public @interface (\\w+)");

    /** By module and name: two modules have a {@code @Length}. */
    private static Map<String, Class<?>> annotations() throws Exception {
        Map<String, Class<?>> out = new TreeMap<>();
        try (var modules = Files.list(Path.of(".."))) {
            for (Path module : modules.filter(m -> Files.isDirectory(m.resolve("src/main/java"))).toList()) {
                Path sources = module.resolve("src/main/java");
                try (var files = Files.walk(sources)) {
                    for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                        if (!DECLARED.matcher(Files.readString(file)).find()) continue;
                        String name = sources.relativize(file).toString().replace('\\', '.').replace('/', '.').replaceAll("\\.java$", "");
                        if (!name.startsWith("io.github.b077as.summer.")) continue;
                        out.put(module.getFileName() + " @" + name.substring(name.lastIndexOf('.') + 1), Class.forName(name));
                    }
                }
            }
        }
        // what the compiler makes of a repeated one: nobody writes it
        Set<Class<?>> containers = new HashSet<>();
        for (Class<?> type : out.values()) {
            Repeatable repeatable = type.getAnnotation(Repeatable.class);
            if (repeatable != null) containers.add(repeatable.value());
        }
        out.values().removeAll(containers);
        return out;
    }

    @Test
    void everyAnnotationIsInTheReference() throws Exception {
        Map<String, String> pages = Map.of("core", "core", "web", "web", "data", "data", "redis", "redis", "scheduler", "scheduler", "security", "security", "pages", "page",
                "openapi", "openapi", "test", "test");
        Map<String, Class<?>> annotations = annotations();
        assertTrue(annotations.size() > 70, annotations.keySet().toString());
        List<String> wrong = new ArrayList<>();
        Map<String, Set<String>> known = new TreeMap<>();
        for (var entry : annotations.entrySet()) {
            String module = entry.getKey().replaceAll("^summer-| @.*", "");
            String page = pages.get(module);
            if (page == null) {
                wrong.add(entry.getKey() + ": there is no page for the annotations of " + module);
                continue;
            }
            Class<?> type = entry.getValue();
            known.computeIfAbsent(page, p -> new HashSet<>()).add(type.getSimpleName());
            String text = section(page, type.getSimpleName());
            if (text == null) wrong.add(entry.getKey() + " is missing in " + page + "-annotations.md");
            else check(entry.getKey(), type, text, wrong);
        }
        for (var page : known.entrySet()) {
            var headings = Pattern.compile("(?m)^## `@(\\w+)`$").matcher(Files.readString(file(page.getKey()))).results().map(m -> m.group(1)).toList();
            headings.stream().filter(h -> !page.getValue().contains(h)).forEach(h -> wrong.add("@" + h + " is on a page and not in the code"));
        }
        assertEquals("", String.join("\n", wrong));
    }

    private static Path file(String page) { return Path.of("pages/reference", page + "-annotations.md"); }

    private static String section(String page, String name) throws IOException {
        String text = Files.readString(file(page)).replace("\r\n", "\n");
        int start = text.indexOf("\n## `@" + name + "`\n");
        if (start < 0) return null;
        int end = text.indexOf("\n## ", start + 5);
        return text.substring(start, end < 0 ? text.length() : end);
    }

    private static void check(String name, Class<?> type, String text, List<String> wrong) throws IllegalAccessException {
        if (!text.contains("**Goes on:**")) wrong.add(name + ": the page does not say where it goes");
        Method[] values = type.getDeclaredMethods();
        if (values.length == 0 && !text.contains("**Values:** none")) wrong.add(name + ": say that it has no values");
        Set<String> names = new HashSet<>();
        for (Method value : values) {
            names.add(value.getName());
            String[] row = text.lines().filter(l -> l.startsWith("| `" + value.getName() + "` |")).map(l -> l.split(" \\| ")).findFirst().orElse(null);
            if (row == null) {
                wrong.add(name + ": the value " + value.getName() + " is missing");
                continue;
            }
            String expected = expected(value.getDefaultValue());
            if (!row[2].equals(expected)) wrong.add(name + ": the default of " + value.getName() + " is " + expected + ", not " + row[2]);
            Class<?> kind = value.getReturnType().isArray() ? value.getReturnType().componentType() : value.getReturnType();
            if (kind.isEnum() && kind.getName().contains(".summer.")) {
                for (Object constant : kind.getEnumConstants()) if (!text.contains("| `" + constant + "` |")) wrong.add(name + ": explain " + constant);
            }
        }
        text.lines().filter(l -> l.matches("\\| `\\w+` \\|[^|]*\\|[^|]*\\|.+\\|")).map(l -> l.substring(3, l.indexOf('`', 3)))
                .filter(v -> !names.contains(v)).forEach(v -> wrong.add(name + " has no value " + v));
        for (Field constant : type.getDeclaredFields()) {
            if (!text.contains(type.getSimpleName() + "." + constant.getName())) wrong.add(name + ": explain " + constant.getName() + " = " + constant.get(null));
        }
    }

    private static String expected(Object value) {
        if (value == null) return "required";
        if (value.equals("") || value == void.class || value.getClass().isArray() && Array.getLength(value) == 0) return "none";
        if (value.equals(Integer.MAX_VALUE) || value.equals(Long.MIN_VALUE) || value.equals(Long.MAX_VALUE)) return "none";
        return "`" + (value instanceof Class<?> c ? c.getSimpleName() : value) + "`";
    }
}
