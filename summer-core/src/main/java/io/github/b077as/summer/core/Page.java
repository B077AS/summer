package io.github.b077as.summer.core;

import java.util.Iterator;
import java.util.List;

/** One page of a longer list. {@code number} starts at 1. The {@code <sm-pager>} of summer-pages shows the links. */
public record Page<T>(List<T> items, int number, int size, long total) implements Iterable<T> {
    public Page {
        if (size < 1) throw new IllegalArgumentException("a page holds at least one item");
        number = Math.max(1, number);
        items = List.copyOf(items);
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

    @Override public Iterator<T> iterator() { return items.iterator(); }
}
