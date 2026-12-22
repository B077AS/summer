package sample.service;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Events;
import lombok.RequiredArgsConstructor;
import sample.config.NotesConfig;
import sample.model.Note;
import sample.model.NoteAdded;
import sample.repository.NotesRepository;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

/** Constructor injection, written by Lombok. */
@Component
@RequiredArgsConstructor
public class NotesService {
    private final NotesRepository repository;
    private final NotesConfig config;
    private final Clock clock;
    private final Events events;

    public Note add(String text) {
        Note note = repository.add(text, clock.instant(), config.limit());
        events.publish(new NoteAdded(note));
        return note;
    }

    public List<Note> search(String text) {
        return repository.all().stream().filter(n -> n.text().contains(text)).toList();
    }

    public Optional<Note> find(long id) {
        return repository.find(id);
    }

    public boolean remove(long id) {
        return repository.remove(id);
    }
}
