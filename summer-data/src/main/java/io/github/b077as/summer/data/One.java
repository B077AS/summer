package io.github.b077as.summer.data;

import io.github.b077as.json.annotation.JsonAsValue;

import java.util.Objects;

/**
 * The row on the other side of a {@link Link}. It is only there when the query said {@link Load}. It takes no part in
 * equality: two rows are the same row whatever was loaded with them.
 */
@SuppressWarnings("exports")   // json77 is optional: without it the annotation is simply not there
public final class One<T> {
    private final String name;
    private final boolean loaded;
    private final T value;

    private One(String name, boolean loaded, T value) {
        this.name = name;
        this.loaded = loaded;
        this.value = value;
    }

    public static <T> One<T> notLoaded(String name) { return new One<>(name, false, null); }

    public static <T> One<T> of(T value) { return new One<>("", true, value); }

    public boolean loaded() { return loaded; }

    /** Null when the key points nowhere. */
    public T get() {
        if (!loaded) throw new IllegalStateException(name + " was not loaded: add @Load(\"" + name + "\") to the query");
        return value;
    }

    /** The row, or null if it was not loaded or there is none. It is what JSON shows. */
    @JsonAsValue public T orNull() { return value; }

    @Override public boolean equals(Object o) { return o instanceof One<?>; }
    @Override public int hashCode() { return 1; }
    @Override public String toString() { return loaded ? Objects.toString(value) : "(not loaded)"; }
}
