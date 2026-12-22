package io.github.b077as.summer.processor;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import java.util.ArrayList;
import java.util.List;

/** Reads annotations by name: the processor does not depend on the modules that declare them. */
final class Annotations {
    private Annotations() { }

    static AnnotationMirror find(Element e, String qualified) {
        for (AnnotationMirror m : e.getAnnotationMirrors()) {
            if (((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualified)) return m;
        }
        return null;
    }

    static boolean has(Element e, String qualified) { return find(e, qualified) != null; }

    /** What was written, or null if the attribute was left out. */
    static Object value(AnnotationMirror m, String attribute) {
        if (m == null) return null;
        for (var entry : m.getElementValues().entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(attribute)) return entry.getValue().getValue();
        }
        return null;
    }

    static List<String> strings(AnnotationMirror m, String attribute) {
        List<String> out = new ArrayList<>();
        if (value(m, attribute) instanceof List<?> list) for (Object o : list) out.add((String) ((AnnotationValue) o).getValue());
        return out;
    }
}
