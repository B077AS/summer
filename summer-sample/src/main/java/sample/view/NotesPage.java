package sample.view;

import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.pages.View;
import io.github.b077as.summer.web.Input;
import lombok.Getter;
import lombok.Setter;
import sample.model.NewNote;
import sample.model.Note;

/** The list and its form, drawn by templates/notes.html. */
@View("notes")
@Getter
@Setter
public class NotesPage {
    private Page<Note> notes;
    private Input<NewNote> form;
}
