package io.github.b077as.summer.web;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** For generated code: reads the fields of an {@link Input} and collects everything that is wrong with them. */
public final class Binding {
    final Form form;
    final Check check = new Check();
    private final Set<String> unreadable = new HashSet<>();

    Binding(Form form) { this.form = form; }

    /** A text field as sent; null if the form does not have it. */
    public String text(String name) { return form.field(name).orElse(null); }

    /** A number, enum and the like; null if the field is missing or left blank, or cannot be read. */
    public <T> T one(String name, Function<String, T> type) {
        String text = text(name);
        return text == null || text.isBlank() ? null : convert(name, text, type);
    }

    public <T> List<T> many(String name, Function<String, T> type) {
        List<T> out = new ArrayList<>();
        for (String text : form.fields(name)) {
            T value = convert(name, text, type);
            if (value != null) out.add(value);
        }
        return out;
    }

    /** A checkbox: a browser leaves it out when it is not ticked. */
    public boolean flag(String name) { return form.field(name).map(v -> !v.equalsIgnoreCase("false")).orElse(false); }

    private <T> T convert(String name, String text, Function<String, T> type) {
        try {
            return type.apply(text);
        } catch (RuntimeException e) {
            unreadable.add(name);
            check.invalid(name);
            return null;
        }
    }

    /** For a primitive, which cannot be left empty. */
    public void required(String name, Object value) {
        if (value == null && !unreadable.contains(name)) check.required(name, null);
    }

    /** Runs a field's constraints, unless it could not even be read. */
    public <T> void check(String name, T value, BiConsumer<T, Check> constraints) {
        if (!unreadable.contains(name)) constraints.accept(value, check);
    }

    public boolean ok() { return check.found().isEmpty(); }
}
