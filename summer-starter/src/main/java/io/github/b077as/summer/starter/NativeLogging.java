package io.github.b077as.summer.starter;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.joran.spi.JoranException;

/**
 * In a native image Logback is set up while the image is built, with a configuration of the starter's own: this reads the
 * application's, once the binary runs. Kept apart from {@link LogBridge}, as Logback need not be there.
 */
final class NativeLogging {
    private NativeLogging() { }

    static void configure(Object factory) {
        if (!(factory instanceof LoggerContext context)) return;
        context.reset();
        try {
            new ContextInitializer(context).autoConfig();
        } catch (JoranException e) {
            throw new IllegalStateException("logback could not be configured", e);
        }
    }
}
