package sample;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Events;
import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Constructor injection, written by Lombok. */
@Component
@RequiredArgsConstructor
public class Notes {
    private final NotesConfig config;
    private final Clock clock;
    private final Events events;
    private final List<Note> notes = new ArrayList<>();
    private long lastId;

    public synchronized Note add(String text) {
        if (notes.size() >= config.limit()) notes.removeFirst();
        Note note = new Note(++lastId, text, clock.instant());
        notes.add(note);
        events.publish(new NoteAdded(note));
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
