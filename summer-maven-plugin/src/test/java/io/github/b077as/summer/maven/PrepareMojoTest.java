package io.github.b077as.summer.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrepareMojoTest {
    @TempDir Path classes;

    @Test void onlyClassesAreDeleted() throws IOException {
        Path view = Files.createDirectories(classes.resolve("app/view"));
        for (String name : new String[] {"Page.class", "Page_View.class", "page.html"}) Files.createFile(view.resolve(name));
        Files.createFile(classes.resolve("application.properties"));
        PrepareMojo.clear(classes);
        assertFalse(Files.exists(view.resolve("Page.class")));
        assertFalse(Files.exists(view.resolve("Page_View.class")));
        assertTrue(Files.exists(view.resolve("page.html")));
        assertTrue(Files.exists(classes.resolve("application.properties")));
    }

    @Test void nothingIsCompiledYet() throws IOException {
        PrepareMojo.clear(classes.resolve("none"));
    }
}
