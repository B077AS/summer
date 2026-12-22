package io.github.b077as.summer.processor;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The application's {@code messages.properties} and {@code messages_<language>.properties}, read at build time: which
 * languages there are, and whether the keys the templates ask for exist.
 */
record PageMessages(Set<String> keys, Set<String> languages) {
    private static final Pattern FILE = Pattern.compile("messages_([a-z]{2,3}(?:_[A-Z]{2})?)\\.properties");

    static final class Invalid extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Invalid(String message) { super(message); }
    }

    static PageMessages read(Path resources) throws IOException {
        Path main = resources.resolve("messages.properties");
        Set<String> keys = Files.isRegularFile(main) ? load(main).stringPropertyNames() : Set.of();
        Map<String, Path> others = new TreeMap<>();
        if (Files.isDirectory(resources)) {
            try (Stream<Path> files = Files.list(resources)) {
                files.forEach(f -> {
                    Matcher m = FILE.matcher(f.getFileName().toString());
                    if (m.matches()) others.put(m.group(1), f);
                });
            }
        }
        if (!others.isEmpty() && keys.isEmpty()) throw new Invalid("there are translations but no messages.properties to fall back on");
        for (var other : others.entrySet()) {
            for (String key : load(other.getValue()).stringPropertyNames()) {
                // Summer's own words need not be repeated in the default file
                if (!keys.contains(key) && !key.startsWith("error.") && !key.startsWith("ago.")) {
                    throw new Invalid(other.getValue().getFileName() + " has " + key + ", which messages.properties does not: a typing mistake?");
                }
            }
        }
        return new PageMessages(keys, others.keySet());
    }

    private static Properties load(Path file) throws IOException {
        Properties out = new Properties();
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            out.load(in);
        }
        return out;
    }

    void used(String key, Function<String, RuntimeException> fail) {
        if (!keys.contains(key)) throw fail.apply("messages.properties has no " + key);
    }

    /** The expression that makes the generated page's bundle. */
    String bundle(String owner) {
        StringJoiner out = new StringJoiner(", ", PageCompiler.PACKAGE + "PageBundle.of(" + owner + ".class, " + !keys.isEmpty(), ")");
        out.setEmptyValue("");
        out.add("");
        for (String language : languages) out.add(WiringWriter.quote(language));
        return out.toString();
    }
}
