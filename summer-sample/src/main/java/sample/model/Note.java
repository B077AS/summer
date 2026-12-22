package sample.model;

import io.github.b077as.summer.openapi.Example;

import java.time.Instant;

/**
 * A stored note.
 *
 * @param id        its number, given when it is added
 * @param text      what to remember
 * @param createdAt when it was added
 */
public record Note(@Example("1") long id, @Example("buy milk") String text, Instant createdAt) { }
