package sample.service;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.On;
import lombok.extern.java.Log;
import sample.model.NoteAdded;

/** Reacts to events without {@link NotesService} knowing about it. */
@Log
@Component
public class ActivityLog {
    @On
    public void on(NoteAdded event) {
        log.info("note " + event.note().id() + " added");
    }
}
