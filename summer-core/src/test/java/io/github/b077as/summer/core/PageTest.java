package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PageTest {
    @Test void aPageMayHoldNullAndDoesNotChange() {
        List<String> column = new ArrayList<>(Arrays.asList("a", null));
        Page<String> page = new Page<>(column, 1, 20, 2);
        column.clear();
        assertEquals(Arrays.asList("a", null), page.items());
        assertThrows(UnsupportedOperationException.class, () -> page.items().add("b"));
        assertEquals(1, Page.of(Arrays.asList("a", null), 2, 1).items().size());
    }
}
