package sample.controller;

import io.github.b077as.summer.core.On;
import io.github.b077as.summer.openapi.Doc;
import io.github.b077as.summer.http.Response;
import io.github.b077as.summer.web.Controller;
import io.github.b077as.summer.web.Get;

import sample.model.Note;
import sample.model.NoteAdded;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** New notes as they are added, as server-sent events: {@code curl -N localhost:8080/feed}. */
@Controller("/feed")
public class FeedController {
    private final Set<BlockingQueue<Note>> readers = ConcurrentHashMap.newKeySet();

    @On
    public void on(NoteAdded event) {
        readers.forEach(queue -> queue.offer(event.note()));   // a reader that has fallen 100 notes behind misses some
    }

    @Get
    @Doc(produces = "text/event-stream")
    public void follow(Response response) {
        response.events(events -> {
            BlockingQueue<Note> queue = new ArrayBlockingQueue<>(100);
            readers.add(queue);
            try {
                events.comment("following");
                while (true) {
                    Note note = queue.poll(15, TimeUnit.SECONDS);
                    if (note == null) events.comment("still here");     // fails once the reader has left
                    else events.send("note", note.text());
                }
            } finally {
                readers.remove(queue);
            }
        });
    }
}
