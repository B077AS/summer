package io.github.b077as.summer.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One page of a longer list. {@code number} starts at 1. The {@code <sm-pager>} of summer-pages shows the links.
 * <p>
 * As JSON it is {@code {"items":[...],"number":1,"size":20,"total":57}}. It is deliberately not {@link Iterable}: JSON
 * libraries would then write the items alone. In Java loop over {@link #items()}; a template's {@code sm-each} takes the page.
 */
public record Page<T>(List<T> items, int number, int size, long total) {
    public Page {
        if (size < 1) throw new IllegalArgumentException("a page holds at least one item");
        number = Math.max(1, number);
        items = Collections.unmodifiableList(new ArrayList<>(items));     // not List.copyOf: a column may hold null
    }

    /** Cuts a page out of a list that is already whole. A number past the end gives an empty page. */
    public static <T> Page<T> of(List<T> all, int number, int size) {
        int page = Math.max(1, number);
        int from = (int) Math.min((long) (page - 1) * size, all.size());
        return new Page<>(all.subList(from, (int) Math.min((long) from + size, all.size())), page, size, all.size());
    }

    public int pages() { return (int) Math.max(1, (total + size - 1) / size); }

    public boolean hasPrevious() { return number > 1; }

    public boolean hasNext() { return number < pages(); }
}
