package sample.config;

import io.github.b077as.summer.core.Config;
import io.github.b077as.summer.core.Default;

/** The {@code notes.*} properties, typed and checked at startup. */
@Config("notes")
public record NotesConfig(@Default("100") int limit) {
}
