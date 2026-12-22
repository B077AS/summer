package sample.model;

import io.github.b077as.summer.web.NotFound;

/** Answers 404: the status comes from the class it extends, so no exception handler is needed. */
public class NoteNotFound extends NotFound {
    private static final long serialVersionUID = 1L;

    public NoteNotFound(long id) {
        super("no note " + id);
    }
}
