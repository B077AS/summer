package io.github.b077as.summer.data;

import io.github.b077as.json.annotation.JsonAsValue;

import java.util.List;

/** The rows that point here through a {@link Link}. They are only there when the query said {@link Load}. */
@SuppressWarnings("exports")   // json77 is optional: without it the annotation is simply not there
public final class Many<T> {
    private final String name;
    private final List<T> values;

    private Many(String name, List<T> values) {
        this.name = name;
        this.values = values;
    }

    public static <T> Many<T> notLoaded(String name) { return new Many<>(name, null); }

    public static <T> Many<T> of(List<T> values) { return new Many<>("", List.copyOf(values)); }

    public boolean loaded() { return values != null; }

    public List<T> get() {
        if (values == null) throw new IllegalStateException(name + " was not loaded: add @Load(\"" + name + "\") to the query");
        return values;
    }

    /** The rows, or null if they were not loaded. It is what JSON shows. */
    @JsonAsValue public List<T> orNull() { return values; }

    @Override public boolean equals(Object o) { return o instanceof Many<?>; }
    @Override public int hashCode() { return 1; }
    @Override public String toString() { return values == null ? "(not loaded)" : values.toString(); }
}
