package io.github.b077as.summer.security;

import io.github.b077as.summer.core.Events;

/** Publishes events so that a broken listener cannot turn a logout or a failed login into something else. */
final class Audit {
    private Audit() { }

    static void publish(Events events, SecurityEvent event) {
        try {
            events.publish(event);
        } catch (RuntimeException e) {
            System.getLogger("io.github.b077as.summer.security")
                    .log(System.Logger.Level.ERROR, "security: a listener failed on " + event.getClass().getSimpleName(), e);
        }
    }

    /** What a stranger typed must not be able to write lines into a log. */
    static String clean(String text) {
        return text.codePoints().map(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029 ? '?' : c)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }
}
