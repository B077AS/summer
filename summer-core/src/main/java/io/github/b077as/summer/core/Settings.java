package io.github.b077as.summer.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * The layered configuration. Highest priority first: overrides and {@code --key=value} arguments, system properties,
 * environment variables, {@code application-<profile>.properties} (file, then classpath), {@code application.properties}
 * (file, then classpath). Keys match ignoring case, {@code -} and {@code _}. {@code ${key}} and {@code ${key:default}}
 * are resolved in property files only: environment variables and arguments are taken literally.
 */
public final class Settings {
    private static final Pattern PROFILE_NAME = Pattern.compile("[A-Za-z0-9_-]+");
    private static final int MAX_DEPTH = 16;

    record Value(String raw, String source, String key, boolean literal) { }

    static final class Unresolved extends RuntimeException {
        private static final long serialVersionUID = 1L;
        Unresolved(String message) { super(message, null, false, false); }
    }

    private final List<Map<String, Value>> explicit;   // arguments and system properties, above the environment
    private final Map<String, String> env;
    private final List<Map<String, Value>> files;      // highest first
    private final Set<String> profiles;
    private final Set<String> used = ConcurrentHashMap.newKeySet();

    private Settings(List<Map<String, Value>> explicit, Map<String, String> env, List<Map<String, Value>> files, Set<String> profiles) {
        this.explicit = explicit;
        this.env = env;
        this.files = files;
        this.profiles = profiles;
    }

    static Settings load(ClassLoader loader, Path directory, Map<String, String> env, Properties system, String[] args,
                         Map<String, String> overrides) throws IOException {
        Map<String, Value> cli = new LinkedHashMap<>();
        for (String a : args) {
            if (!a.startsWith("--") || a.length() == 2) continue;
            int eq = a.indexOf('=');
            String key = eq < 0 ? a.substring(2) : a.substring(2, eq);
            put(cli, key, eq < 0 ? "true" : a.substring(eq + 1), "command line", true);
        }
        overrides.forEach((k, v) -> put(cli, k, v, "override", true));
        Map<String, Value> sys = new LinkedHashMap<>();
        for (String name : system.stringPropertyNames()) put(sys, name, system.getProperty(name), "system property", true);
        List<Map<String, Value>> explicit = List.of(cli, sys);

        Loader files = new Loader(loader, directory);
        List<Map<String, Value>> layers = new ArrayList<>();   // lowest first
        files.standard("application.properties", layers);
        Settings early = new Settings(explicit, env, new ArrayList<>(layers.reversed()), Set.of());
        Set<String> profiles = new LinkedHashSet<>();
        for (String p : early.get("summer.profiles").orElse("").split(",")) {
            String name = p.strip();
            if (name.isEmpty()) continue;
            if (!PROFILE_NAME.matcher(name).matches()) {
                throw new ConfigException(List.of("summer.profiles: a profile name may only contain letters, digits, '-' and '_'"));
            }
            profiles.add(name);
        }
        for (String p : profiles) files.standard("application-" + p + ".properties", layers);
        return new Settings(explicit, env, new ArrayList<>(layers.reversed()), Collections.unmodifiableSet(profiles));
    }

    private static void put(Map<String, Value> into, String key, String value, String source, boolean literal) {
        into.put(norm(key), new Value(value, source, key, literal));
    }

    static String norm(String key) {
        return key.replace('[', '.').replace("]", "").replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
    }

    private static final class Loader {
        private final ClassLoader loader;
        private final Path directory;
        private final Set<String> seen = new HashSet<>();

        Loader(ClassLoader loader, Path directory) {
            this.loader = loader;
            this.directory = directory;
        }

        void standard(String name, List<Map<String, Value>> into) throws IOException {
            classpath(name, into, false, 0);
            file(directory.resolve(name), into, false, 0);
            file(directory.resolve("config").resolve(name), into, false, 0);
        }

        private void classpath(String name, List<Map<String, Value>> into, boolean required, int depth) throws IOException {
            Enumeration<URL> found = loader == null ? ClassLoader.getSystemResources(name) : loader.getResources(name);
            if (!found.hasMoreElements()) {
                if (required) throw new ConfigException(List.of("summer.config.import: classpath:" + name + " does not exist"));
                return;
            }
            URL first = found.nextElement();   // the first on the class path wins, as for any resource
            if (!seen.add(first.toString())) return;
            try (InputStream in = first.openStream(); Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                read(r, "classpath:" + name, directory, into, depth);
            }
        }

        private void file(Path path, List<Map<String, Value>> into, boolean required, int depth) throws IOException {
            if (!Files.isRegularFile(path)) {
                if (required) throw new ConfigException(List.of("summer.config.import: file " + path + " does not exist"));
                return;
            }
            if (!seen.add(path.toAbsolutePath().normalize().toString())) return;
            try (Reader r = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                Path parent = path.getParent();
                read(r, path.toString(), parent == null ? directory : parent, into, depth);
            }
        }

        /** Adds this file's layer, then its imports: a later layer wins, so an import overrides the file that imports it. */
        private void read(Reader r, String source, Path base, List<Map<String, Value>> into, int depth) throws IOException {
            Properties p = new Properties();
            BufferedReader text = new BufferedReader(r);
            text.mark(1);
            if (text.read() != 0xFEFF) text.reset();    // PowerShell and others begin a UTF-8 file with it: it would be part of the first key
            p.load(text);
            Map<String, Value> layer = new LinkedHashMap<>();
            for (String k : p.stringPropertyNames().stream().sorted().toList()) put(layer, k, p.getProperty(k), source, false);
            into.add(layer);
            Value imports = layer.get(norm("summer.config.import"));
            if (imports == null) return;
            if (depth >= MAX_DEPTH) throw new ConfigException(List.of("summer.config.import: nested too deeply in " + source));
            for (String entry : imports.raw().split(",")) {
                String target = entry.strip();
                if (target.isEmpty()) continue;
                boolean optional = target.startsWith("optional:");
                if (optional) target = target.substring("optional:".length());
                if (target.startsWith("classpath:")) {
                    classpath(target.substring("classpath:".length()), into, !optional, depth + 1);
                } else {
                    if (target.startsWith("file:")) target = target.substring("file:".length());
                    file(base.resolve(target), into, !optional, depth + 1);
                }
            }
        }
    }

    public Set<String> profiles() { return profiles; }

    /** The resolved value of a key. */
    public Optional<String> get(String key) {
        Value v = find(key);
        return v == null ? Optional.empty() : Optional.of(resolve(v, 0));
    }

    public String get(String key, String otherwise) { return get(key).orElse(otherwise); }

    /** Every key below a prefix (without it) and its value. Environment variables cannot be enumerated and are not included. */
    public Map<String, String> under(String prefix) {
        String n = norm(prefix) + ".";
        Map<String, String> out = new LinkedHashMap<>();
        for (List<Map<String, Value>> group : List.of(files.reversed(), explicit.reversed())) {
            for (Map<String, Value> layer : group) {
                layer.forEach((k, v) -> {
                    if (k.startsWith(n)) get(v.key()).ifPresent(value -> out.put(k.substring(n.length()), value));
                });
            }
        }
        return out;
    }

    /** Where the value of a key comes from, for messages. */
    public String source(String key) {
        Value v = find(key);
        return v == null ? "not set" : v.source();
    }

    private Value find(String key) {
        String n = norm(key);
        used.add(n);
        for (Map<String, Value> layer : explicit) {
            Value v = layer.get(n);
            if (v != null) return v;
        }
        String upper = key.replace('[', '.').replace("]", "").toUpperCase(Locale.ROOT).replace('.', '_');
        for (String name : new String[]{upper.replace('-', '_'), upper.replace("-", "")}) {
            String v = env.get(name);
            if (v != null) return new Value(v, "environment variable " + name, key, true);
        }
        for (Map<String, Value> layer : files) {
            Value v = layer.get(n);
            if (v != null) return v;
        }
        return null;
    }

    String resolveText(String text) { return resolve(new Value(text, "default", "", false), 0); }

    private String resolve(Value v, int depth) {
        String raw = v.raw();
        if (v.literal() || !raw.contains("${")) return raw;
        if (depth >= MAX_DEPTH) throw new Unresolved("placeholders are circular or nested too deeply");
        StringBuilder out = new StringBuilder();
        int at = 0;
        while (at < raw.length()) {
            int open = raw.indexOf("${", at);
            if (open < 0) {
                out.append(raw, at, raw.length());
                break;
            }
            out.append(raw, at, open);
            int close = closing(raw, open + 2);
            if (close < 0) throw new Unresolved("'${' without '}'");
            String inside = raw.substring(open + 2, close);
            int colon = inside.indexOf(':');
            String name = colon < 0 ? inside : inside.substring(0, colon);
            String exact = env.get(name);
            Value found = exact != null ? new Value(exact, "environment", name, true) : find(name);
            if (found != null) out.append(resolve(found, depth + 1));
            else if (colon >= 0) out.append(resolve(new Value(inside.substring(colon + 1), v.source(), name, false), depth + 1));
            else throw new Unresolved("nothing defines ${" + name + "}");
            if (out.length() > 1 << 16) throw new Unresolved("placeholders expand to more than 64 KiB");
            at = close + 1;
        }
        return out.toString();
    }

    private static int closing(String s, int from) {
        int open = 1;
        for (int i = from; i < s.length(); i++) {
            if (s.charAt(i) == '{') open++;
            else if (s.charAt(i) == '}' && --open == 0) return i;
        }
        return -1;
    }

    /** True if the key or anything below it is set (environment included). */
    boolean anyUnder(String prefix) {
        String n = norm(prefix);
        for (List<Map<String, Value>> group : List.of(explicit, files)) {
            for (Map<String, Value> layer : group) {
                for (String k : layer.keySet()) if (k.equals(n) || k.startsWith(n + ".")) return true;
            }
        }
        String upper = prefix.toUpperCase(Locale.ROOT).replace('.', '_');
        for (String p : new String[]{upper.replace('-', '_'), upper.replace("-", "")}) {
            for (String name : env.keySet()) if (name.equals(p) || name.startsWith(p + "_")) return true;
        }
        return false;
    }

    /** The next key segment under a prefix, as written. Environment variables cannot be enumerated reliably and are not included. */
    Set<String> childNames(String prefix) {
        String n = norm(prefix);
        int depth = n.split("\\.").length;
        Map<String, String> names = new LinkedHashMap<>();
        for (List<Map<String, Value>> group : List.of(files, explicit)) {
            for (Map<String, Value> layer : group) {
                layer.forEach((k, v) -> {
                    if (!k.startsWith(n + ".")) return;
                    String[] segments = v.key().replace('[', '.').replace("]", "").split("\\.");
                    if (segments.length > depth) names.putIfAbsent(norm(segments[depth]), segments[depth]);
                });
            }
        }
        return new LinkedHashSet<>(names.values());
    }

    /** Keys written by the user under a bound prefix that nothing read: usually typos. */
    List<String> unusedUnder(List<String> prefixes) {
        List<String> out = new ArrayList<>();
        for (Map<String, Value> layer : files) {
            layer.forEach((k, v) -> {
                for (String prefix : prefixes) {
                    if (k.startsWith(norm(prefix) + ".") && !used.contains(k)) {
                        out.add(v.key() + " (" + v.source() + ")");
                        return;
                    }
                }
            });
        }
        return out;
    }
}
