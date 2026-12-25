package io.github.b077as.summer.maven;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** summer-app has no parent and its children have versions of their own, so its version is written by hand, twice. */
class SummerAppTest {
    @Test void itHasTheVersionOfEverythingElse() throws IOException {
        String version = first(Files.readString(Path.of("../pom.xml")), "version");
        String app = Files.readString(Path.of("../summer-app/pom.xml"));
        assertEquals(List.of(version, version), List.of(first(app, "version"), first(app, "summer.version")));
    }

    private static String first(String pom, String element) {
        var m = Pattern.compile("<" + Pattern.quote(element) + ">([^<]+)<").matcher(pom);
        assertTrue(m.find(), element);
        return m.group(1);
    }
}
