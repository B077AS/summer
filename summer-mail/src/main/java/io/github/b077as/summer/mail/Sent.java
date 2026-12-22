package io.github.b077as.summer.mail;

import java.util.List;

/**
 * What {@code mail.capture=true} keeps instead of sending, for tests.
 *
 * @param recipients every address it would go to, blind copies included
 * @param raw        the message as it would be handed to the server
 */
public record Sent(String id, String from, List<String> recipients, String subject, String text, String html, String raw) { }
