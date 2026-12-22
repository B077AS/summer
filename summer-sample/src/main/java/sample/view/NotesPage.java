package sample.view;

import io.github.b077as.summer.pages.Page;
import io.github.b077as.summer.pages.View;
import sample.model.Note;

/** The list, drawn by templates/notes.html. */
@View("notes")
public record NotesPage(Page<Note> notes) { }
