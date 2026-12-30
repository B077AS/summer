package io.github.b077as.summer.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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

    @Test void aChangeFileThatIsGoneDoesNotStay(@TempDir Path project) throws IOException {
        Path resources = project.resolve("resources"), elsewhere = project.resolve("elsewhere");
        for (Path file : new Path[] {resources.resolve("db/changes/1.sql"), elsewhere.resolve("changes/3.sql"),
                classes.resolve("db/changes/1.sql"), classes.resolve("db/changes/2.sql"), classes.resolve("db/blog/changes/1.sql"),
                classes.resolve("db/changes/3.sql"), classes.resolve("db/seed.sql")}) {
            Files.createDirectories(file.getParent());
            Files.createFile(file);
        }
        PrepareMojo.forget(classes, List.of(new PrepareMojo.Source(resources, null), new PrepareMojo.Source(elsewhere, "db")));
        assertTrue(Files.exists(classes.resolve("db/changes/1.sql")));
        assertTrue(Files.exists(classes.resolve("db/changes/3.sql")), "from resources with a target path");
        assertFalse(Files.exists(classes.resolve("db/changes/2.sql")));
        assertFalse(Files.exists(classes.resolve("db/blog/changes/1.sql")));
        assertTrue(Files.exists(classes.resolve("db/seed.sql")), "not a change file");
    }

    @Test void nothingIsCompiledYet() throws IOException {
        PrepareMojo.clear(classes.resolve("none"));
    }
}
