package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

class WsFuzzTest {
    /** Random and damaged frames end in exactly one {@code closed} call, with messages within the limit. */
    @Test void fuzz() {
        int rounds = Integer.getInteger("summer.fuzz.rounds", 20_000);
        Random random = new Random(Long.getLong("summer.fuzz.seed", 11));
        ServerConfig cfg = ServerConfig.builder().maxMessageBytes(200).build();
        Request request = new Request(Method.GET, "/ws", "/ws", null, false, new Headers(), new byte[0], null, null);
        int[] closed = {0};
        SocketHandler handler = new SocketHandler() {
            @Override public void message(WebSocket s, String text) { assertTrue(text.length() <= 200); }
            @Override public void message(WebSocket s, byte[] b) { assertTrue(b.length <= 200); }
            @Override public void closed(WebSocket s, int code, String reason) { closed[0]++; }
        };
        for (int round = 0; round < rounds; round++) {
            ByteArrayOutputStream in = new ByteArrayOutputStream();
            for (int i = random.nextInt(5); i >= 0; i--) {
                int[] opcodes = {0, 1, 2, 8, 9, 10, 3};
                in.write((random.nextBoolean() ? 0x80 : 0) | (random.nextInt(8) == 0 ? 0x40 : 0) | opcodes[random.nextInt(opcodes.length)]);
                byte[] payload = new byte[random.nextInt(random.nextInt(10) == 0 ? 400 : 20)];
                random.nextBytes(payload);
                if (payload.length < 126) {
                    in.write(0x80 | payload.length);
                } else {
                    in.write(0xfe);
                    in.write(payload.length >> 8);
                    in.write(payload.length);
                }
                in.writeBytes(new byte[4]);
                in.writeBytes(payload);
            }
            byte[] bytes = in.toByteArray();
            if (random.nextInt(3) == 0) bytes[random.nextInt(bytes.length)] = (byte) random.nextInt(256);
            boolean deflate = random.nextBoolean();
            new WsSession(null, cfg, handler, request, new WsUpgrade.Accepted(new byte[0], null, deflate), () -> { })
                    .run(new ByteArrayInputStream(bytes), new ByteArrayOutputStream());
            assertTrue(closed[0] == round + 1, "round " + round);
        }
    }
}
