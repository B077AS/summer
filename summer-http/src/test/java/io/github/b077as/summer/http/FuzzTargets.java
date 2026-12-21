package io.github.b077as.summer.http;

import com.code_intelligence.jazzer.junit.FuzzTest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Coverage-guided fuzzing (Jazzer) of the three readers that take bytes from strangers. A normal build only replays the
 * seeds. To fuzz one of them: {@code JAZZER_FUZZ=1 mvn -pl summer-http test -Dtest=FuzzTargets#hpack}. A finding is saved
 * under {@code src/test/resources} and is then replayed by every build.
 */
class FuzzTargets {
    @FuzzTest(maxDuration = "3m")
    void hpack(byte[] input) {
        HpackDecoder decoder = new HpackDecoder(4096, 4096, 50);
        int[] total = {0};
        // the first byte splits the rest into two blocks, so that the table carries over
        int split = input.length == 0 ? 0 : Math.min(input[0] & 0xff, input.length - 1);
        try {
            decoder.decode(input, Math.min(1, input.length), split, (name, value) -> total[0] += name.length() + value.length() + 32);
            assertTrue(total[0] <= 4096);
            total[0] = 0;
            int from = Math.min(1 + split, input.length);
            decoder.decode(input, from, input.length - from, (name, value) -> total[0] += name.length() + value.length() + 32);
            assertTrue(total[0] <= 4096);
        } catch (HpackException expected) {
            // the connection ends here
        }
        assertTrue(decoder.tableSize() <= 4096);
    }

    @FuzzTest(maxDuration = "3m")
    void h2Frames(byte[] input) throws IOException {
        H2FrameReader reader = new H2FrameReader(new ByteArrayInputStream(input), 1024);
        try {
            for (H2Frame frame = reader.next(); frame != null; frame = reader.next()) {
                if (frame instanceof H2Frame.HeaderBlock block) assertTrue(block.block().length <= 1024);
            }
        } catch (H2Error | EOFException expected) {
            // the connection ends here
        }
    }

    @FuzzTest(maxDuration = "3m")
    void webSocketFrames(byte[] input) {
        if (input.length == 0) return;
        int[] closed = {0};
        SocketHandler handler = new SocketHandler() {
            @Override public void message(WebSocket s, String text) { assertTrue(text.length() <= 512); }
            @Override public void message(WebSocket s, byte[] b) { assertTrue(b.length <= 512); }
            @Override public void closed(WebSocket s, int code, String reason) { closed[0]++; }
        };
        ServerConfig config = ServerConfig.builder().maxMessageBytes(512).build();
        Request request = new Request(Method.GET, "/ws", "/ws", null, false, new Headers(), new byte[0], null, null);
        // the first byte chooses whether permessage-deflate was agreed
        WsUpgrade.Accepted accepted = new WsUpgrade.Accepted(new byte[0], null, (input[0] & 1) != 0);
        new WsSession(null, config, handler, request, accepted, () -> { })
                .run(new ByteArrayInputStream(input, 1, input.length - 1), new ByteArrayOutputStream());
        assertTrue(closed[0] == 1);
    }
}
