package io.github.b077as.summer.starter.log;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import io.github.b077as.summer.core.ConfigException;
import io.github.b077as.summer.core.Container;
import io.github.b077as.summer.core.Summer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogTest {
    private static void settings(String... args) {
        try (Container c = Summer.builder(container -> { }).args(args).start()) {
            LogPalette.use(c.settings());
        }
    }

    @AfterEach void back() { settings("--log.colors=off"); }

    /** What the setup prints for one line of each level. */
    private static String printed() {
        PrintStream before = System.out;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        System.setOut(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        try {
            LogSetup setup = new LogSetup();
            setup.setContext(context);
            setup.configure(context);
            var log = context.getLogger("app.Notes");
            log.error("e");
            log.warn("w");
            log.info("è");
            log.debug("d");
        } finally {
            context.stop();
            System.setOut(before);
        }
        return bytes.toString(StandardCharsets.UTF_8).replaceAll("(?m)^\\S+ ", "").replace("\r", "").replace("\u001b", "^");
    }

    @Test void eachLevelHasItsColor() {
        settings("--log.colors=on");
        assertEquals("""
                ^[31mERROR^[0m ^[36mapp.Notes^[0m - e
                ^[33mWARN ^[0m ^[36mapp.Notes^[0m - w
                ^[94mINFO ^[0m ^[36mapp.Notes^[0m - è
                """, printed());
    }

    @Test void othersCanBeChosen() {
        settings("--log.colors=on", "--log.colors.info=bright-green", "--log.colors.error=bold red", "--log.colors.logger=none");
        assertEquals("""
                ^[1;31mERROR^[0m app.Notes - e
                ^[33mWARN ^[0m app.Notes - w
                ^[92mINFO ^[0m app.Notes - è
                """, printed());
    }

    @Test void noneWhenOffOrNotInATerminal() {
        settings("--log.colors=off", "--log.colors.info=green");
        assertEquals("ERROR app.Notes - e\nWARN  app.Notes - w\nINFO  app.Notes - è\n", printed());
    }

    @Test void aWrongColorStopsTheStart() {
        String said = assertThrows(ConfigException.class, () -> settings("--log.colors=yes", "--log.colors.info=blu", "--log.colors.warning=red")).getMessage();
        assertTrue(said.contains("3 configuration problem(s)") && said.contains("log.colors.info is not a color") && said.contains("log.colors.warning"), said);
    }

    @Test void aLogbackXmlHasTheLastWord(@TempDir Path dir) throws Exception {
        settings("--log.colors=on");
        Path xml = Files.writeString(dir.resolve("own.xml"), """
                <configuration>
                    <conversionRule conversionWord="colors" class="io.github.b077as.summer.starter.log.LogColors"/>
                    <appender name="own" class="ch.qos.logback.core.ConsoleAppender">
                        <encoder><pattern>x own %colors(%level) %msg%n</pattern></encoder>
                    </appender>
                    <root level="WARN"><appender-ref ref="own"/></root>
                </configuration>
                """);
        System.setProperty("logback.configurationFile", xml.toString());
        try {
            assertEquals("own ^[31mERROR^[0m e\nown ^[33mWARN^[0m w\n", printed());
        } finally {
            System.clearProperty("logback.configurationFile");
        }
    }

    @Test void logbackFindsTheSetup() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        assertEquals(Level.INFO, context.getLogger("ROOT").getLevel());
        assertFalse(context.getLogger("ROOT").getAppender("console") == null);
    }
}
