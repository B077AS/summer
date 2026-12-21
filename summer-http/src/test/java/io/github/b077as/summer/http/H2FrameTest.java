package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2FrameTest {
    /** type, flags, stream, payload as hex. */
    private static byte[] frame(int type, int flags, int stream, String payload) {
        byte[] p = HexFormat.of().parseHex(payload);
        return ByteBuffer.allocate(9 + p.length).put((byte) 0).putShort((short) p.length).put((byte) type).put((byte) flags)
                .putInt(stream).put(p).array();
    }

    private static H2FrameReader reader(byte[]... frames) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] f : frames) all.writeBytes(f);
        return new H2FrameReader(new ByteArrayInputStream(all.toByteArray()), 1000);
    }

    private static byte[] bytes(ByteBuffer buffer) {
        byte[] out = new byte[buffer.remaining()];
        buffer.get(out);
        return out;
    }

    @Test void goodFrames() throws Exception {
        var data = (H2Frame.Data) reader(frame(0, 0x9, 1, "02aabb0000")).next();
        assertArrayEquals(new byte[] {(byte) 0xaa, (byte) 0xbb}, data.data());
        assertEquals(5, data.flowLength());
        assertTrue(data.endStream());

        var headers = (H2Frame.HeaderBlock) reader(frame(1, 0x29, 1, "01" + "0000000010" + "aabb" + "00"),
                frame(9, 0, 1, "cc"), frame(9, 0x4, 1, "dd")).next();
        assertArrayEquals(HexFormat.of().parseHex("aabbccdd"), headers.block());
        assertTrue(headers.endStream());

        var settings = (H2Frame.Settings) reader(frame(4, 0, 0, "000400010000000300000064")).next();
        assertArrayEquals(new long[] {4, 65536, 3, 100}, settings.values());

        assertEquals(new H2Frame.WindowUpdate(3, 10), reader(frame(8, 0, 3, "0000000a")).next());
        assertEquals(new H2Frame.Reset(3, 8), reader(frame(3, 0, 3, "00000008")).next());
        assertEquals(new H2Frame.Ignored(0x42, 7), reader(frame(0x42, 0xff, 7, "0011")).next());
        assertNull(reader().next());
    }

    @Test void badFramesEndTheConnection() {
        record Bad(int code, byte[]... frames) { }
        int protocol = H2Error.PROTOCOL_ERROR;
        int size = H2Error.FRAME_SIZE_ERROR;
        for (Bad bad : new Bad[] {
                new Bad(protocol, frame(0, 0, 0, "aa")),                       // DATA on stream 0
                new Bad(protocol, frame(0, 0x8, 1, "")),                       // padded, no pad length
                new Bad(protocol, frame(0, 0x8, 1, "02aa")),                   // padding longer than the frame
                new Bad(protocol, frame(1, 0x4, 0, "82")),
                new Bad(protocol, frame(1, 0x24, 1, "0000")),                  // priority does not fit
                new Bad(protocol, frame(2, 0, 0, "0000000000")),
                new Bad(protocol, frame(3, 0, 0, "00000000")),
                new Bad(size, frame(3, 0, 1, "000000")),
                new Bad(protocol, frame(4, 0, 1, "")),
                new Bad(size, frame(4, 0x1, 0, "000000000000")),               // ACK with a payload
                new Bad(size, frame(4, 0, 0, "0000000000")),
                new Bad(protocol, frame(4, 0, 0, "000200000002")),             // ENABLE_PUSH 2
                new Bad(H2Error.FLOW_CONTROL_ERROR, frame(4, 0, 0, "000480000000")),
                new Bad(protocol, frame(4, 0, 0, "000500003fff")),             // frame size under the minimum
                new Bad(protocol, frame(5, 0, 1, "00000002")),
                new Bad(protocol, frame(6, 0, 1, "0000000000000000")),
                new Bad(size, frame(6, 0, 0, "00")),
                new Bad(protocol, frame(7, 0, 1, "0000000000000000")),
                new Bad(size, frame(7, 0, 0, "00000000")),
                new Bad(size, frame(8, 0, 0, "000000")),
                new Bad(protocol, frame(8, 0, 0, "00000000")),
                new Bad(protocol, frame(9, 0x4, 1, "82")),                     // CONTINUATION on its own
                new Bad(protocol, frame(1, 0, 1, "82"), frame(0, 0, 1, "")),   // block interrupted
                new Bad(protocol, frame(1, 0, 1, "82"), frame(9, 0x4, 3, "")), // by another stream
                new Bad(size, new byte[] {0, 0x40, 0x01, 0, 0, 0, 0, 0, 1}),   // over 16384, refused before reading it
        }) {
            H2Error error = assertThrows(H2Error.class, () -> reader(bad.frames()).next(), HexFormat.of().formatHex(bad.frames()[0]));
            assertEquals(bad.code(), error.code(), HexFormat.of().formatHex(bad.frames()[0]));
        }
        // a PRIORITY of the wrong length, and an empty increment on a stream, only end that stream
        assertEquals(5, assertThrows(H2Error.class, () -> reader(frame(2, 0, 5, "00")).next()).streamId());
        assertEquals(5, assertThrows(H2Error.class, () -> reader(frame(8, 0, 5, "00000000")).next()).streamId());
    }

    @Test void continuationFloodsAreCut() {
        List<byte[]> empty = new ArrayList<>(List.of(frame(1, 0, 1, "")));
        for (int i = 0; i < 1000; i++) empty.add(frame(9, 0, 1, ""));
        assertEquals(H2Error.ENHANCE_YOUR_CALM, assertThrows(H2Error.class, () -> reader(empty.toArray(byte[][]::new)).next()).code());
        byte[] big = frame(9, 0, 1, "00".repeat(600));
        assertEquals(H2Error.ENHANCE_YOUR_CALM, assertThrows(H2Error.class, () -> reader(frame(1, 0, 1, ""), big, big).next()).code());
        assertThrows(EOFException.class, () -> reader(frame(1, 0, 1, "82")).next());
    }

    @Test void whatIsWrittenCanBeRead() throws Exception {
        byte[] block = new byte[40_000];
        new Random(1).nextBytes(block);
        H2FrameReader reader = new H2FrameReader(new ByteArrayInputStream(bytes(H2FrameWriter.headers(1, block, true, 16_384))), 65_536);
        var headers = (H2Frame.HeaderBlock) reader.next();
        assertArrayEquals(block, headers.block());
        assertTrue(headers.endStream());
        reader = reader(bytes(H2FrameWriter.settings(3, 100, 4, 65535)), bytes(H2FrameWriter.settingsAck()),
                bytes(H2FrameWriter.windowUpdate(0, 7)), bytes(H2FrameWriter.goAway(9, 1)), bytes(H2FrameWriter.reset(9, 8)),
                bytes(H2FrameWriter.data(9, new byte[] {1, 2, 3}, 1, 2, true)), bytes(H2FrameWriter.pingAck(new byte[8])));
        assertArrayEquals(new long[] {3, 100, 4, 65535}, ((H2Frame.Settings) reader.next()).values());
        assertTrue(((H2Frame.Settings) reader.next()).ack());
        assertEquals(new H2Frame.WindowUpdate(0, 7), reader.next());
        assertEquals(new H2Frame.GoAway(9, 1), reader.next());
        assertEquals(new H2Frame.Reset(9, 8), reader.next());
        assertArrayEquals(new byte[] {2, 3}, ((H2Frame.Data) reader.next()).data());
        assertTrue(((H2Frame.Ping) reader.next()).ack());
    }

    /** Random frames end in a frame, {@link H2Error} or end of input, and nothing else. */
    @Test void fuzz() throws IOException {
        int rounds = Integer.getInteger("summer.fuzz.rounds", 200_000);
        Random random = new Random(Long.getLong("summer.fuzz.seed", 9));
        for (int round = 0; round < rounds; round++) {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            for (int i = random.nextInt(4); i >= 0; i--) {
                byte[] payload = new byte[random.nextInt(20)];
                random.nextBytes(payload);
                all.writeBytes(frame(random.nextInt(11), random.nextInt(256), random.nextInt(3), HexFormat.of().formatHex(payload)));
            }
            byte[] input = all.toByteArray();
            if (random.nextInt(4) == 0) input[random.nextInt(input.length)] = (byte) random.nextInt(256);
            H2FrameReader reader = new H2FrameReader(new ByteArrayInputStream(input), 64);
            try {
                while (reader.next() != null) { }
            } catch (H2Error | EOFException expected) {
                // the connection ends here
            }
        }
    }
}
