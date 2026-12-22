/** Summer's annotation processor. */
module io.github.b077as.summer.processor {
    requires java.compiler;
    requires static jdk.compiler;   // only for the imports behind a @throws name
    requires io.github.b077as.summer.core;
    requires io.github.b077as.summer.scheduler;
    requires io.github.b077as.json;
    provides javax.annotation.processing.Processor
            with io.github.b077as.summer.processor.SummerProcessor, io.github.b077as.summer.processor.ClaimProcessor;
}
