package sample.view;

import io.github.b077as.summer.pages.View;
import sample.model.Note;

/** One note, shown in a modal. */
@View("note")
public record NotePage(Note note) { }
