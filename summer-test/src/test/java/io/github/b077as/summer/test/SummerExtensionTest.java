package io.github.b077as.summer.test;

import io.github.b077as.summer.core.Container;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a test method may take: components, and what JUnit itself gives. */
@SummerTest(SummerExtensionTest.Demo.class)
class SummerExtensionTest {
    static final class Demo { }

    public record Greeter(String word) { }

    @Test void aComponentAndTheContainer(Greeter greeter, Container app) {
        assertEquals("hello", greeter.word());
        assertTrue(app.has(Greeter.class));
        assertFalse(app.has(TestInfo.class));
    }

    @ParameterizedTest
    @CsvSource({"a, 1", "b, 2"})
    void argumentsOfAParameterizedTestAndAComponent(String text, int number, Greeter greeter) {
        assertEquals(number, text.charAt(0) - 'a' + 1);
        assertEquals("hello", greeter.word());
    }

    @Test void whatJUnitKnows(TestInfo info, Greeter greeter) {
        assertTrue(info.getDisplayName().contains("whatJUnitKnows"));
        assertEquals("hello", greeter.word());
    }
}
