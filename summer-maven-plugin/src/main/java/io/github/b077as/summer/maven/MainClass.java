package io.github.b077as.summer.maven;

import java.io.IOException;
import java.lang.classfile.Annotation;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** Finds the class with {@code @App} among the compiled ones, without loading any. */
final class MainClass {
    private static final String APP = "Lio/github/b077as/summer/core/App;";

    private MainClass() { }

    /** The names of all classes with {@code @App}. */
    static List<String> in(Path classes) throws IOException {
        List<String> found = new ArrayList<>();
        if (!Files.isDirectory(classes)) return found;
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).sorted().toList()) {
                ClassModel type = ClassFile.of().parse(file);
                List<Annotation> annotations = type.findAttribute(Attributes.runtimeInvisibleAnnotations()).map(a -> a.annotations()).orElse(List.of());
                if (annotations.stream().noneMatch(a -> a.className().equalsString(APP))) continue;
                String name = type.thisClass().asInternalName().replace('/', '.');
                boolean startsItself = type.methods().stream().anyMatch(m -> m.methodName().equalsString("main"))
                        || type.superclass().stream().noneMatch(s -> s.asInternalName().equals("java/lang/Object"));
                if (!startsItself) throw new IOException(name + " has @App but no main method. Add one, or name the class that has it: <mainClass>");
                found.add(name);
            }
        }
        return found;
    }

    /** @param configured what the pom says, or null */
    static String of(Path classes, String configured) throws IOException {
        if (configured != null && !configured.isBlank()) return configured.strip();
        List<String> found = in(classes);
        if (found.size() == 1) return found.getFirst();
        if (found.isEmpty()) throw new IOException("no class with @App in " + classes + ". Is this the application? Otherwise name the class to start: <mainClass>");
        throw new IOException("several classes have @App: " + String.join(", ", found) + ". Name the one to start: <mainClass>");
    }
}
