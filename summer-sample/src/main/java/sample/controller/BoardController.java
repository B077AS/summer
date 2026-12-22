package sample.controller;

import io.github.b077as.summer.pages.Page;
import io.github.b077as.summer.web.BadRequest;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Delete;
import io.github.b077as.summer.web.Form;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.Post;
import lombok.RequiredArgsConstructor;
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
        return new NotesPage(Page.of(notes.search(""), page.orElse(1), 5));
    }

    @Get("/{id}")
    public NotePage note(long id) {
        return new NotePage(notes.find(id).orElseThrow(() -> new NoteNotFound(id)));
    }

    @Post
    public NotesPage add(Form form) {
        String text = form.field("text").map(String::strip).orElse("");
        if (text.isEmpty() || text.length() > 500) throw new BadRequest("a note has 1 to 500 characters");
        notes.add(text);
        return board(Optional.empty());
    }

    @Delete("/{id}")
    public NotesPage remove(long id) {
        if (!notes.remove(id)) throw new NoteNotFound(id);
        return board(Optional.empty());
    }
}
