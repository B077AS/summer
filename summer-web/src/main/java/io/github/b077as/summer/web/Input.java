package io.github.b077as.summer.web;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A form as a route parameter: {@code add(Input<NoteForm> form)}. The fields are read into the record and its constraints
 * run. Nothing is thrown when they fail: the route looks at {@link #ok()} and draws the page again, with {@link #error}
 * beside each field and {@link #text} in it. A page that shows the form before anything was sent uses {@link #empty()}.
 */
public final class Input<T> {
    private final T value;
    private final Form form;
    private final Map<String, String> errors = new LinkedHashMap<>();
    private final Map<String, String[]> codes = new LinkedHashMap<>();

    private Input() {
        this.value = null;
        this.form = null;
    }

    Input(Binding binding, T value) {
        this.value = value;
        this.form = binding.form;
        for (Invalid.Violation v : binding.check.found()) errors.putIfAbsent(v.field(), v.message());
        codes.putAll(binding.check.codes);
    }

    /** Nothing sent yet: no values and no errors. */
    public static <T> Input<T> empty() { return new Input<>(); }

    public boolean ok() { return value != null && errors.isEmpty(); }

    /** The record; only when {@link #ok()}. */
    public T value() {
        if (!ok()) throw new IllegalStateException("the form has errors: look at ok() first");
        return value;
    }

    /** What was typed into a field, to put it back; empty if nothing was. */
    public String text(String name) { return form == null ? "" : form.field(name).orElse(""); }

    public Optional<String> error(String name) { return Optional.ofNullable(errors.get(name)); }

    /** Field name to the first thing wrong with it. */
    public Map<String, String> errors() { return Collections.unmodifiableMap(errors); }

    /**
     * The code of a field's error and its limit, for translating: {@code required}, {@code min-characters},
     * {@code max-characters}, {@code min-elements}, {@code max-elements}, {@code min}, {@code max}, {@code number},
     * {@code format}, {@code email}, {@code invalid}. Empty for a {@link #reject rejection} of the application's own.
     */
    public List<String> code(String name) {
        String[] code = codes.get(name);
        return code == null ? List.of() : List.of(code);
    }

    /** An error only the application can know about, such as a name that is taken. */
    public Input<T> reject(String name, String message) {
        errors.put(name, message);
        codes.remove(name);
        return this;
    }
}
