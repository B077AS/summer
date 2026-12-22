package sample.service;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.On;
import lombok.extern.slf4j.Slf4j;
import sample.model.NoteAdded;

/** Reacts to events without {@link NotesService} knowing about it. */
@Slf4j
@Component
public class ActivityLog {
    @On
    public void on(NoteAdded event) {
        log.info("note {} added", event.note().id());
    }
}
