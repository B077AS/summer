package sample.controller;

import io.github.b077as.summer.http.WebSocket;
import io.github.b077as.summer.web.JsonSocket;
import io.github.b077as.summer.web.Receive;
import io.github.b077as.summer.web.Socket;
import sample.model.ChatLine;

/**
 * A WebSocket chat: whatever one person says, everybody hears. In the console of a page served by this application:
 * {@code const s = new WebSocket("ws://localhost:8080/chat"); s.onmessage = e => console.log(e.data);
 * s.onopen = () => s.send('{"type": "SAY", "payload": {"text": "hi"}}')}
 */
@Socket("/chat")
public class ChatSocket extends JsonSocket<WebSocket> {
    /** Everybody may come in, and there is nothing to remember about them. */
    @Override
    protected WebSocket connected(WebSocket socket) {
        return socket;
    }

    @Receive("SAY")
    public void say(ChatLine line) {
        send(everybody -> true, "SAID", line);
    }
}
