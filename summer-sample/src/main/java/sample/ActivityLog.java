package sample;

import io.github.b077as.summer.core.Component;
import io.github.b077as.summer.core.On;
import lombok.extern.slf4j.Slf4j;

/** Reacts to events without {@link Notes} knowing about it. */
@Slf4j
@Component
public class ActivityLog {
    @On
    void on(NoteAdded event) {
        log.info("note {} added", event.note().id());
    }
}
