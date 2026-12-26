package sample.model;

import io.github.b077as.summer.data.Id;
import io.github.b077as.summer.data.Length;
import io.github.b077as.summer.data.Table;
import io.github.b077as.summer.openapi.Example;

import java.time.Instant;

/**
 * A stored note.
 *
 * @param id        its number, given when it is added
 * @param text      what to remember
 * @param createdAt when it was added
 */
@Table("notes")
public record Note(@Id @Example("1") long id, @Length(max = 500) @Example("buy milk") String text, Instant createdAt) {
}
