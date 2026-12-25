package io.github.b077as.summer.starter;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Settings;
import io.github.b077as.summer.starter.log.LogPalette;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

/**
 * Sends {@code java.util.logging}, which Lombok's {@code @Log} and many libraries use, to SLF4J, so that there is one log
 * with one configuration. The wiring makes it before any other component. It stays out of the way when the application
 * configures {@code java.util.logging} itself, or when SLF4J's backend is that very logging. {@code java.util.logging}
 * still drops what is below its own level, {@code INFO}.
 */
@Component
public class LogBridge {
    public LogBridge(Settings settings) {
        LogPalette.use(settings);
        if ("runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))
                && LoggerFactory.getILoggerFactory().getClass().getName().equals("ch.qos.logback.classic.LoggerContext")) {
            NativeLogging.configure(LoggerFactory.getILoggerFactory());
        }
        if (System.getProperty("java.util.logging.config.file") != null || System.getProperty("java.util.logging.config.class") != null) return;
        // slf4j-jdk14 as the backend would hand every line back and forth for ever
        if (LoggerFactory.getILoggerFactory().getClass().getName().startsWith("org.slf4j.jul.")) return;
        if (SLF4JBridgeHandler.isInstalled()) return;
        SLF4JBridgeHandler.removeHandlersForRootLogger();
        SLF4JBridgeHandler.install();
    }
}
