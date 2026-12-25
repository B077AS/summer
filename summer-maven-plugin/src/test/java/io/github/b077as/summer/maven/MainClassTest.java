package io.github.b077as.summer.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainClassTest {
    @TempDir Path tmp;

    private Path compile(String... namesAndBodies) throws IOException {
        List<String> command = new ArrayList<>(List.of("-proc:none", "-cp", System.getProperty("java.class.path"), "-d", tmp.resolve("classes").toString()));
        for (int i = 0; i < namesAndBodies.length; i += 2) {
            Path file = tmp.resolve(namesAndBodies[i] + ".java");
            Files.writeString(file, "package t; import io.github.b077as.summer.core.App; " + namesAndBodies[i + 1]);
            command.add(file.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, command.toArray(String[]::new)));
        return tmp.resolve("classes");
    }

    @Test void theClassWithApp() throws IOException {
        Path classes = compile("Notes", "@App class Notes { void main() { } }", "Other", "class Other { void main() { } }");
        assertEquals("t.Notes", MainClass.of(classes, null));
        assertEquals("t.Other", MainClass.of(classes, " t.Other "));
    }

    @Test void severalOrNoneOrOneThatCannotStartAreExplained() throws IOException {
        Path two = compile("A", "@App class A { void main() { } }", "B", "@App class B { void main() { } }");
        assertTrue(assertThrows(IOException.class, () -> MainClass.of(two, null)).getMessage().contains("t.A, t.B"));
        assertTrue(assertThrows(IOException.class, () -> MainClass.of(tmp.resolve("nothing"), null)).getMessage().contains("<mainClass>"));
        Path without = compile("A", "@App class A { }", "B", "class B { }");
        assertTrue(assertThrows(IOException.class, () -> MainClass.of(without, null)).getMessage().contains("no main method"));
    }
}
