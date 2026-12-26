package sample.controller;

import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Delete;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.Input;
import io.github.b077as.summer.web.Post;
import lombok.RequiredArgsConstructor;
import sample.model.NewNote;
import sample.model.NoteNotFound;
import sample.service.NotesService;
import sample.view.NotePage;
import sample.view.NotesPage;

import java.util.Optional;

/** The same notes as HTML, at {@code /board}. */
@Controller("/board")
@RequiredArgsConstructor
public class BoardController {
    private final NotesService notes;

    @Get
    public NotesPage board(Optional<Integer> page) {
        return show(page.orElse(1), Input.empty());
    }

    @Get("/{id}")
    public NotePage note(long id) {
        NotePage page = new NotePage();
        page.setNote(notes.find(id).orElseThrow(() -> new NoteNotFound(id)));
        return page;
    }

    /** A form that breaks a constraint of {@link NewNote} is drawn again, with the error beside the field. */
    @Post
    public NotesPage add(Input<NewNote> form) {
        if (!form.ok()) return show(1, form);
        notes.add(form.value().text().strip());
        return board(Optional.empty());
    }

    @Delete("/{id}")
    public NotesPage remove(long id) {
        if (!notes.remove(id)) throw new NoteNotFound(id);
        return board(Optional.empty());
    }

    private NotesPage show(int number, Input<NewNote> form) {
        NotesPage page = new NotesPage();
        page.setNotes(notes.page(number));
        page.setForm(form);
        return page;
    }
}
