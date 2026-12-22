package sample;

import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Delete;
import io.github.b077as.summer.web.Get;
import io.github.b077as.summer.web.NotFound;
import io.github.b077as.summer.web.Post;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Optional;

@Controller("/notes")
@RequiredArgsConstructor
public class NotesController {
    private final Notes notes;

    @Get
    List<Note> list(Optional<String> search) {
        return notes.all().stream().filter(n -> n.text().contains(search.orElse(""))).toList();
    }

    @Get("/{id}")
    Optional<Note> one(long id) {   // empty is a 404
        return notes.find(id);
    }

    @Post
    Note add(NewNote body) {
        return notes.add(body.text());
    }

    /** @throws NotFound there is no note with that number */
    @Delete("/{id}")
    void remove(long id) {
        if (!notes.remove(id)) throw new NotFound("no note " + id);
    }
}
