/** Summer's annotation processor. */
module io.github.b077as.summer.processor {
    requires java.compiler;
    requires io.github.b077as.summer.core;
    provides javax.annotation.processing.Processor
            with io.github.b077as.summer.processor.SummerProcessor, io.github.b077as.summer.processor.ClaimProcessor;
}
