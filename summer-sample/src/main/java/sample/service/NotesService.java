package sample.service;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Events;
import io.github.b077as.summer.core.Page;
import io.github.b077as.summer.core.PageRequest;
import io.github.b077as.summer.data.Transaction;
import io.github.b077as.summer.data.Tx;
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

    /** One transaction: the oldest notes make room, the new one is stored. Others hear of it once that is committed. */
    @Tx
    public Note add(String text) {
        while (repository.count() >= config.limit()) repository.oldest().ifPresent(old -> repository.delete(old.id()));
        Note note = repository.save(new Note(0, text, clock.instant()));
        Transaction.afterCommit(() -> events.publish(new NoteAdded(note)));
        return note;
    }

    public List<Note> search(String text) {
        return repository.matching("%" + text + "%");
    }

    public Page<Note> page(int number) {
        return repository.all(new PageRequest(number, 5));
    }

    public Optional<Note> find(long id) {
        return repository.find(id);
    }

    public boolean remove(long id) {
        return repository.delete(id);
    }
}
