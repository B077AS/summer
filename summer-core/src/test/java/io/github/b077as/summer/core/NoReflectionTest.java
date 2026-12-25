package io.github.b077as.summer.core;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.PoolEntry;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** No reflection and no classpath scanning in the framework core but for one lookup by name, checked on the compiled classes. */
class NoReflectionTest {
    private static final Pattern FORBIDDEN_TYPE = Pattern.compile("java/lang/reflect/.*|java/util/ServiceLoader|sun/.*|jdk/internal/.*");
    private static final Pattern FORBIDDEN_CLASS_METHOD = Pattern.compile("forName|newInstance|get(Declared)?(Method|Field|Constructor|Annotation|Record).*");

    static List<String> offences(Path classes) throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(classes)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                for (PoolEntry e : ClassFile.of().parse(file).constantPool()) {
                    if (e instanceof ClassEntry c && FORBIDDEN_TYPE.matcher(c.asInternalName()).matches()) {
                        found.add(file.getFileName() + " uses " + c.asInternalName());
                    }
                    if (e instanceof MemberRefEntry m && m.owner().asInternalName().equals("java/lang/Class")
                            && FORBIDDEN_CLASS_METHOD.matcher(m.name().stringValue()).matches()) {
                        found.add(file.getFileName() + " calls Class." + m.name().stringValue());
                    }
                }
            }
        }
        return found;
    }

    @Test void theCoreDoesNotReflect() throws IOException, URISyntaxException {
        Path classes = Path.of(Container.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        try (Stream<Path> files = Files.walk(classes)) {
            assertTrue(files.anyMatch(f -> f.endsWith("Container.class")), "scanning the wrong place: " + classes);
        }
        assertEquals(List.of("Generated.class calls Class.forName", "Generated.class calls Class.getConstructor",
                "Generated.class uses java/lang/reflect/Constructor"), offences(classes).stream().sorted().toList());
    }
}
