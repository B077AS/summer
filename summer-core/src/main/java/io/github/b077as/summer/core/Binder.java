package io.github.b077as.summer.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Reads the values below one prefix. Used by generated binders: problems are collected, not thrown, so that all of them
 * can be reported together. An empty name means the prefix itself.
 */
public final class Binder {
    private static final int MAX_ELEMENTS = 10_000;

    private final Settings settings;
    private final String prefix;
    private final List<String> problems;
    private final int before;

    Binder(Settings settings, String prefix, List<String> problems) {
        this.settings = settings;
        this.prefix = prefix;
        this.problems = problems;
        this.before = problems.size();
    }

    private String key(String name) {
        if (name.isEmpty()) return prefix;
        return prefix.isEmpty() ? name : prefix + "." + name;
    }

    private Binder child(String name) { return new Binder(settings, key(name), problems); }

    /** True if this binder has recorded a problem. */
    public boolean failed() { return problems.size() > before; }

    public boolean has(String name) { return settings.anyUnder(key(name)); }

    private String raw(String key) {
        try {
            return settings.get(key).orElse(null);
        } catch (Settings.Unresolved e) {
            problems.add(key + ": " + e.getMessage() + " (" + settings.source(key) + ")");
            return null;
        }
    }

    private <T> T convert(String key, String text, Converter<T> converter, String source) {
        try {
            return converter.parse().apply(text);
        } catch (RuntimeException e) {
            problems.add(key + ": expected " + converter.expected() + " (" + source + ")");
            return null;
        }
    }

    private <T> T read(String key, Converter<T> converter, String otherwise) {
        int size = problems.size();
        String text = raw(key);
        if (text != null) return convert(key, text, converter, settings.source(key));
        if (problems.size() != size || otherwise == null) return null;
        try {
            return convert(key, settings.resolveText(otherwise), converter, "default");
        } catch (Settings.Unresolved e) {
            problems.add(key + ": " + e.getMessage() + " (default)");
            return null;
        }
    }

    public <T> T required(String name, Converter<T> converter) {
        int size = problems.size();
        T value = read(key(name), converter, null);
        if (value == null && problems.size() == size) problems.add(key(name) + ": required, " + converter.expected());
        return value;
    }

    public <T> T value(String name, Converter<T> converter, String otherwise) { return read(key(name), converter, otherwise); }

    public <T> Optional<T> optional(String name, Converter<T> converter) { return Optional.ofNullable(read(key(name), converter, null)); }

    /** {@code name=a,b,c} or {@code name[0]=a}, {@code name[1]=b}. Absent means empty. */
    public <T> List<T> list(String name, Converter<T> converter, String otherwise) {
        String key = key(name);
        List<T> out = new ArrayList<>();
        int size = problems.size();
        String joined = raw(key);
        if (joined == null && problems.size() == size && raw(key + ".0") != null) {
            for (int i = 0; i < MAX_ELEMENTS && raw(key + "." + i) != null; i++) add(out, read(key + "." + i, converter, null));
            return List.copyOf(out);
        }
        String source = joined == null ? "default" : settings.source(key);
        if (joined == null) {
            try {
                joined = otherwise == null ? "" : settings.resolveText(otherwise);
            } catch (Settings.Unresolved e) {
                problems.add(key + ": " + e.getMessage() + " (default)");
                return List.of();
            }
        }
        if (!joined.isBlank()) for (String part : joined.split(",")) add(out, convert(key, part.strip(), converter, source));
        return List.copyOf(out);
    }

    private static <T> void add(List<T> to, T value) {
        if (value != null) to.add(value);
    }

    public <T> Map<String, T> map(String name, Converter<T> converter) {
        Map<String, T> out = new LinkedHashMap<>();
        for (String k : settings.childNames(key(name))) {
            T v = read(key(name) + "." + k, converter, null);
            if (v != null) out.put(k, v);
        }
        return Collections.unmodifiableMap(out);
    }

    public <T> T nested(String name, Function<Binder, T> bind) { return bind.apply(child(name)); }

    public <T> Optional<T> optionalNested(String name, Function<Binder, T> bind) {
        return has(name) ? Optional.ofNullable(bind.apply(child(name))) : Optional.empty();
    }

    public <T> List<T> nestedList(String name, Function<Binder, T> bind) {
        List<T> out = new ArrayList<>();
        for (int i = 0; i < MAX_ELEMENTS && has(name + "." + i); i++) add(out, bind.apply(child(name + "." + i)));
        return List.copyOf(out);
    }

    public <T> Map<String, T> nestedMap(String name, Function<Binder, T> bind) {
        Map<String, T> out = new LinkedHashMap<>();
        for (String k : settings.childNames(key(name))) {
            T v = bind.apply(child(name + "." + k));
            if (v != null) out.put(k, v);
        }
        return Collections.unmodifiableMap(out);
    }

    /** Runs the constructor, unless a value was bad. An exception from it (a validating record) becomes a problem. */
    public <T> T build(Supplier<T> constructor) {
        if (failed()) return null;
        try {
            return constructor.get();
        } catch (IllegalArgumentException | NullPointerException | IllegalStateException e) {
            problems.add((prefix.isEmpty() ? "(root)" : prefix) + ": rejected: " + e.getMessage());
            return null;
        }
    }
}
