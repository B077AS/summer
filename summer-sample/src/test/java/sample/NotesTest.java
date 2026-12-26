package sample;

import io.github.b077as.summer.test.SummerTest;
import io.github.b077as.summer.test.TestClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole application, over a real connection on a free port. */
@SummerTest(value = NotesApp.class, server = true)
class NotesTest {
    @Test
    void notesCanBeAddedListedAndRemoved(TestClient client) {
        String added = client.post("/notes").json("{\"text\":\"buy milk\"}").send().expect(200).text();
        assertTrue(added.contains("\"id\":1") && added.contains("buy milk"), added);
        assertTrue(client.get("/notes/1").send().expect(200).text().contains("buy milk"));
        assertEquals("[]", client.get("/notes?search=bread").send().text());
        client.delete("/notes/1").send().expect(204);
        client.get("/notes/1").send().expect(404);
    }

    @Test
    void theFormShowsWhatIsWrongInTheReadersLanguage(TestClient client) {
        String page = client.post("/board").header("Accept-Language", "it-CH,it;q=0.9").form(java.util.Map.of("text", "")).send().expect(200).text();
        assertTrue(page.contains("<html lang=\"it-CH\">") && page.contains("scrivi prima qualcosa"), page);
        assertTrue(client.get("/board").send().expect(200).text().contains("Nothing yet"));
    }

    @Test
    void anEmptyNoteIsRefused(TestClient client) {
        assertTrue(client.post("/notes").json("{\"text\":\"\"}").send().expect(400).text().contains("\"text\""));
    }
}
