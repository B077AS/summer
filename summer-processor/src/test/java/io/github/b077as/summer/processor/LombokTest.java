package io.github.b077as.summer.processor;

import io.github.b077as.summer.core.Container;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Lombok matrix. */
class LombokTest {
    @TempDir Path dir;

    @Test void componentsAndConfigurationWrittenWithLombok() throws Exception {
        Compile c = new Compile(dir).withLombok().sources("t",
                "@App public class Main { }",
                "@lombok.Data @Config(\"data\") public class DataConfig { private String name = \"d\"; private int size = 1; }",
                "@lombok.Value @Config(\"value\") public class ValueConfig { String name; }",
                "@lombok.Getter @lombok.Setter @Config(\"bean\") public class AccessorConfig { private String name = \"g\"; }",
                "@lombok.Value @lombok.Builder public class Plain { String text; }",
                "@lombok.Getter @lombok.experimental.SuperBuilder public abstract class Base { private final Log log;"
                        + " protected Base(Log log) { this.log = log; } }",
                "@Component public class Log { }",
                "@Component public class Sub extends Base { public Sub(Log log) { super(log); } }",
                "@Component @lombok.RequiredArgsConstructor public class Required { private final Log log;"
                        + " @Config(\"data.name\") private final String name; public String name() { return name; } }",
                "@Component @lombok.AllArgsConstructor public class All { private final Required required; }",
                "@Component @lombok.Value public class ValueComponent { Required required; }",
                "@Component @lombok.Builder public class Built { private final Log log; }",
                "@Component @lombok.Data public class DataComponent { private final All all; }",
                "@Component @lombok.extern.java.Log public class Logged { public Logged(Sub s) { log.fine(\"built\"); } }",
                "@Component public class Report implements java.util.function.Supplier<String> { private final String s;"
                        + " public Report(Required r, DataConfig d, ValueConfig v, AccessorConfig a, ValueComponent x, Built b, DataComponent y) {"
                        + " s = r.name() + \" \" + d.getSize() + \" \" + v.getName() + \" \" + a.getName()"
                        + " + Plain.builder().text(\"!\").build().getText(); }"
                        + " public String get() { return s; } }")
                .expectSuccess();
        c.resource("lombok.marker", "");
        try (Container app = c.app("t.MainWiring").property("data.name", "n").property("data.size", "5").property("value.name", "v").start()) {
            assertEquals("n 5 v g!", c.value(app, "t.Report"));
        }
    }

    @Test void theWrongProcessorOrderIsExplained() throws Exception {
        // without Lombok on the processor path there is no generated constructor, which is what running it second looks like
        Compile c = new Compile(dir).sources("t", "@App public class Main { }",
                "@Component @lombok.RequiredArgsConstructor public class A { private final Main main; }");
        assertFalse(c.ok);
        assertTrue(c.errors().contains("list lombok FIRST"), c.errors());
    }
}
