package sample.controller;

import io.github.b077as.summer.http.SocketHandler;
import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.Socket;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A WebSocket chat: whatever one person sends, everybody gets. In the console of a page served by this application:
 * {@code const s = new WebSocket("ws://localhost:8080/chat"); s.onmessage = e => console.log(e.data); s.onopen = () => s.send("hi")}
 */
@Socket("/chat")
public class ChatSocket implements SocketHandler {
    private final Set<WebSocket> people = ConcurrentHashMap.newKeySet();

    @Override
    public void open(WebSocket socket) {
        people.add(socket);
    }

    @Override
    public void message(WebSocket from, String text) {
        for (WebSocket person : people) {
            try {
                person.send(text);
            } catch (IOException gone) {
                people.remove(person);
            }
        }
    }

    @Override
    public void closed(WebSocket socket, int code, String reason) {
        people.remove(socket);
    }
}
