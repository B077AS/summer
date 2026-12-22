package sample.view;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.pages.View;
import io.github.b077as.summer.web.Input;
import sample.model.NewNote;
import sample.model.Note;

/** The list and its form, drawn by templates/notes.html. */
@View("notes")
public record NotesPage(Page<Note> notes, Input<NewNote> form) { }
