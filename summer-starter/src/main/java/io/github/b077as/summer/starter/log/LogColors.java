package io.github.b077as.summer.starter.log;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.pattern.CompositeConverter;

import java.util.Locale;

/**
 * Colors a part of a log line by its level, as the {@code log.colors} properties say. Summer's own log uses it. In a
 * {@code logback.xml} of yours:
 * {@snippet lang=xml :
 * <conversionRule conversionWord="colors" class="io.github.b077as.summer.starter.log.LogColors"/>
 * <pattern>%d{HH:mm:ss.SSS} %colors(%-5level) %colors(%logger{36}){logger} - %msg%n</pattern>
 * }
 */
public class LogColors extends CompositeConverter<ILoggingEvent> {
    @Override protected String transform(ILoggingEvent event, String text) {
        String part = getFirstOption();
        String code = LogPalette.code(part != null ? part : event.getLevel().toString().toLowerCase(Locale.ROOT));
        return code == null ? text : "\u001b[" + code + "m" + text + "\u001b[0m";
    }
}
