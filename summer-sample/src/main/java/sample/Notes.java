package sample;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.Events;
import lombok.RequiredArgsConstructor;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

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

    public synchronized List<Note> all() {
        return List.copyOf(notes);
    }
}
