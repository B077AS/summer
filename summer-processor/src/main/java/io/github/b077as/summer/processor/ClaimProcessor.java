package io.github.b077as.summer.processor;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import java.util.Set;

/**
 * Claims Summer's own annotations so that {@code -Xlint:all} does not report them as unprocessed. Separate from
 * {@link SummerProcessor}, which must see every round (for partial compiles) and therefore cannot claim anything.
 */
@SupportedAnnotationTypes({"io.github.b077as.summer.core.*", "io.github.b077as.summer.web.*", "io.github.b077as.summer.stomp.*", "io.github.b077as.summer.security.*", "io.github.b077as.summer.scheduler.*", "io.github.b077as.summer.openapi.*", "io.github.b077as.json.annotation.*", "io.github.b077as.summer.pages.*", "io.github.b077as.summer.data.*", "io.github.b077as.summer.redis.*"})
public final class ClaimProcessor extends AbstractProcessor {
    @Override public SourceVersion getSupportedSourceVersion() { return SourceVersion.latestSupported(); }

    @Override public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) { return true; }
}
