package io.github.b077as.summer.processor;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.tools.FileObject;
import javax.tools.StandardLocation;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.StringJoiner;

/**
 * Javadoc, also of classes that are not being compiled now. A class file does not keep comments, so those of every compiled
 * class are saved beside it, under {@code META-INF/summer/docs/}: for partial compiles, and for another module's jar.
 */
final class DocStore {
    private static final String FOLDER = "META-INF/summer/docs/";

    private final ProcessingEnvironment env;
    private final Path output;
    private final Map<String, Properties> loaded = new HashMap<>();

    /** @param output the class output directory */
    DocStore(ProcessingEnvironment env, Path output) {
        this.env = env;
        this.output = output;
    }

    /** The comment of a type, method or field, or null. */
    String doc(Element e) {
        String comment = env.getElementUtils().getDocComment(e);
        if (comment != null) return comment;
        TypeElement type = e instanceof TypeElement t ? t : e.getEnclosingElement() instanceof TypeElement t ? t : null;
        if (type == null) return null;
        return saved(type).getProperty(key(e));
    }

    private static String key(Element e) {
        if (e instanceof TypeElement) return "";
        if (!(e instanceof ExecutableElement method)) return e.getSimpleName().toString();
        StringJoiner parameters = new StringJoiner(",", e.getSimpleName() + "(", ")");
        for (VariableElement p : method.getParameters()) parameters.add(p.asType().toString().replaceAll("@\\S+ ", ""));
        return parameters.toString();
    }

    private String file(TypeElement type) { return FOLDER + env.getElementUtils().getBinaryName(type) + ".properties"; }

    private Properties saved(TypeElement type) {
        return loaded.computeIfAbsent(file(type), name -> {
            Properties out = new Properties();
            try {
                Path own = output.resolve(name);
                if (Files.isRegularFile(own)) {
                    try (Reader r = Files.newBufferedReader(own, StandardCharsets.UTF_8)) {
                        out.load(r);
                    }
                    return out;
                }
                FileObject dependency = env.getFiler().getResource(StandardLocation.CLASS_PATH, "", name);
                try (InputStream in = dependency.openInputStream(); Reader r = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    out.load(r);
                }
            } catch (IOException | IllegalArgumentException e) {
                // no comments saved for it
            }
            return out;
        });
    }

    /** Saves the comments of a type being compiled, and of its nested types. */
    void save(TypeElement type) {
        Map<String, String> comments = new LinkedHashMap<>();
        add(comments, type);
        for (Element member : type.getEnclosedElements()) {
            if (member instanceof TypeElement nested) save(nested);
            // only what the description can use: the other comments are nobody's business outside the source
            else if (member.getKind() == ElementKind.FIELD || member.getKind() == ElementKind.METHOD && answers(member)) add(comments, member);
        }
        String name = file(type);
        // an emptied file, not a missing one: the comments may just have been deleted
        if (comments.isEmpty() && !Files.exists(output.resolve(name))) return;
        Properties p = new Properties();
        p.putAll(comments);
        try (Writer w = env.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", name, List.of(type).toArray(Element[]::new)).openWriter()) {
            p.store(w, null);
        } catch (IOException e) {
            // already written in this compilation
        }
        loaded.remove(name);
    }

    /** A route, by its annotation, or its counterpart in a {@code @DocsFor} type. */
    private static boolean answers(Element method) {
        return method.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().startsWith(Routes.WEB))
                || method.getEnclosingElement().getAnnotationMirrors().stream()
                .anyMatch(a -> a.getAnnotationType().toString().equals(ApiSpec.PACKAGE + "DocsFor"));
    }

    private void add(Map<String, String> comments, Element e) {
        String comment = env.getElementUtils().getDocComment(e);
        if (comment != null && !comment.isBlank()) comments.put(key(e), comment);
    }
}
