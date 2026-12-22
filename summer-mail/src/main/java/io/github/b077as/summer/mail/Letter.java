package io.github.b077as.summer.mail;

import java.util.List;

/** A message composed and ready for a server: what {@link Outbox} stores until it is gone. */
public record Letter(String id, String from, List<String> recipients, String message, boolean international) { }
