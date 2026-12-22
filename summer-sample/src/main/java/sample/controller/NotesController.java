package sample.controller;

import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Delete;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.Post;
import lombok.RequiredArgsConstructor;
import sample.model.NewNote;
import sample.model.Note;
import sample.model.NoteNotFound;
import sample.service.NotesService;

import java.util.List;
import java.util.Optional;

// Routes only. What Swagger UI says about them is in sample.docs.NotesDocs and resources/api-docs.
@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final NotesService notes;

    @Get
    public List<Note> list(Optional<String> search) {
        return notes.search(search.orElse(""));
    }

    @Get("/{id}")
    public Note one(long id) {
        return notes.find(id).orElseThrow(() -> new NoteNotFound(id));
    }

    @Post
    public Note add(NewNote body) {
        return notes.add(body.text());
    }

    @Delete("/{id}")
    public void remove(long id) {
        if (!notes.remove(id)) throw new NoteNotFound(id);
    }
}
