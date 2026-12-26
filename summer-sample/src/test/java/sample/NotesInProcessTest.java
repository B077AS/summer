package sample;

import io.github.b077as.summer.test.SummerTest;
import io.github.b077as.summer.test.TestClient;
import org.junit.jupiter.api.Test;
import sample.model.Note;
import sample.service.NotesService;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The same application without a socket, and with a component taken from the container. */
@SummerTest(NotesApp.class)
class NotesInProcessTest {
    @Test
    void aNoteAddedInCodeIsServed(NotesService notes, TestClient client) {
        notes.add("from the test");
        assertEquals("from the test", client.get("/notes/1").send().expect(200).json(Note.class).text());
    }
}
