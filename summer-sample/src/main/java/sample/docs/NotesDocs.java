package sample.docs;

import io.github.b077as.summer.openapi.Doc;
import io.github.b077as.summer.openapi.DocsFor;
import io.github.b077as.summer.openapi.Example;
import io.github.b077as.summer.openapi.Failure;
import sample.controller.NotesController;
import sample.model.NewNote;
import sample.model.NoteNotFound;

import java.util.Optional;

/** Write, read and remove short notes. */
@DocsFor(NotesController.class)
interface NotesDocs {
    @Doc(value = "List the notes", description = "All of them, oldest first, or only those containing the searched text.")
    void list(@Doc("text the note must contain") @Example("milk") Optional<String> search);

    @Doc("Read one note")
    @Failure(value = NoteNotFound.class, when = "there is no note with that number")
    void one(@Doc("the note's number") @Example("1") long id);

    @Doc(value = "Add a note", description = "Past `notes.limit` notes, the oldest one is dropped.")
    void add(NewNote body);

    @Doc("Remove a note")
    @Failure(value = NoteNotFound.class, when = "there is no note with that number")
    void remove(@Doc("the note's number") @Example("1") long id);
}
