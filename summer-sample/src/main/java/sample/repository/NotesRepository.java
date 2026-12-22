package sample.repository;

import io.github.b077as.summer.core.Component;
import sample.model.Note;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Where notes are kept: in memory here, in a database in a real application. */
@Component
public class NotesRepository {
    private final List<Note> notes = new ArrayList<>();
    private long lastId;

    /** Stores a note, dropping the oldest ones so that no more than {@code limit} remain. */
    public synchronized Note add(String text, Instant createdAt, int limit) {
        while (!notes.isEmpty() && notes.size() >= limit) notes.removeFirst();
        Note note = new Note(++lastId, text, createdAt);
        notes.add(note);
        return note;
    }

    public synchronized Optional<Note> find(long id) {
        return notes.stream().filter(n -> n.id() == id).findFirst();
    }

    public synchronized boolean remove(long id) {
        return notes.removeIf(n -> n.id() == id);
    }

    public synchronized List<Note> all() {
        return List.copyOf(notes);
    }
}
