package io.github.b077as.summer.http;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HpackTest {
    private static List<String> decode(HpackDecoder decoder, byte[] block) throws HpackException {
        List<String> out = new ArrayList<>();
        decoder.decode(block, 0, block.length, (name, value) -> out.add(name + ": " + value));
        return out;
    }

    private static byte[] hex(String text) { return HexFormat.of().parseHex(text); }

    @Test void theTablesAreComplete() {
        assertEquals(61, Hpack.STATIC.length);
        assertEquals("www-authenticate", Hpack.STATIC[60][0]);
    }

    /** RFC 7541 appendix C.3 to C.6: requests and responses, with and without Huffman, the tables carried over. */
    @Test void theExamplesOfTheRfc() throws IOException, HpackException {
        String text;
        try (var in = HpackTest.class.getResourceAsStream("hpack-rfc7541.txt")) {
            text = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
        HpackDecoder decoder = null;
        String group = "";
        int cases = 0;
        for (String one : text.split("(?m)^case ")) {
            if (one.isBlank()) continue;
            String[] lines = one.split("\\R");
            String id = lines[0].strip();
            if (!id.substring(0, 3).equals(group)) {
                group = id.substring(0, 3);
                // the response examples assume a table of 256 octets
                decoder = new HpackDecoder(group.equals("C.5") || group.equals("C.6") ? 256 : 4096, 1 << 16, 100);
            }
            StringBuilder block = new StringBuilder();
            List<String> expected = new ArrayList<>();
            int size = -1;
            for (String line : lines) {
                if (line.startsWith("hex ")) block.append(line.substring(4));
                else if (line.startsWith("field ")) expected.add(line.substring(6));
                else if (line.startsWith("size ")) size = Integer.parseInt(line.substring(5));
            }
            assertEquals(expected, decode(decoder, hex(block.toString())), id);
            assertEquals(size, decoder.tableSize(), id);
            cases++;
        }
        assertEquals(12, cases);
    }

    @Test void brokenBlocksAreRefused() {
        for (String broken : new String[] {
                "80",                  // index 0
                "be",                  // index past the table
                "ff",                  // integer cut off
                "ffffffffffff01",      // integer far too long
                "40",                  // literal with nothing after it
                "4001",                // name shorter than announced
                "400161",              // no value
                "3fe21f",              // table size 4097, over our setting
                "8220",                // size update after a field
                "0001618100",          // Huffman padding of zeros
                "00016182ffff",        // Huffman padding longer than 7 bits
                "00016184ffffffff",    // EOS in a string
        }) {
            assertThrows(HpackException.class, () -> decode(new HpackDecoder(4096, 1 << 16, 100), hex(broken)), broken);
        }
    }

    @Test void theDecodedListIsBounded() throws HpackException {
        ByteArrayOutputStream bomb = new ByteArrayOutputStream();
        bomb.writeBytes(hex("4001617fe902"));               // add "a" with a 488 byte value to the table
        bomb.writeBytes("v".repeat(488).getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < 1000; i++) bomb.write(0xbe);    // and name it a thousand times, one byte each
        HpackException tooLarge = assertThrows(HpackException.class,
                () -> decode(new HpackDecoder(4096, 16 * 1024, 100_000), bomb.toByteArray()));
        assertTrue(tooLarge.tooLarge());
        HpackException tooMany = assertThrows(HpackException.class,
                () -> decode(new HpackDecoder(4096, 1 << 20, 100), bomb.toByteArray()));
        assertTrue(tooMany.tooLarge());
    }

    @Test void whatWeEncodeWeCanDecode() throws HpackException {
        Random random = new Random(1);
        HpackDecoder decoder = new HpackDecoder(4096, 1 << 20, 1000);
        for (int round = 0; round < 2_000; round++) {
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            List<String> sent = new ArrayList<>();
            for (int i = random.nextInt(8); i >= 0; i--) {
                String name = random.nextBoolean() ? Hpack.STATIC[random.nextInt(61)][0] : "x-" + random.nextInt(1000);
                StringBuilder value = new StringBuilder();
                for (int n = random.nextInt(random.nextInt(10) == 0 ? 600 : 30); n > 0; n--) value.append((char) random.nextInt(256));
                HpackEncoder.field(block, name, value.toString());
                sent.add(name + ": " + value);
            }
            assertEquals(sent, decode(decoder, block.toByteArray()));
        }
        assertEquals(0, decoder.tableSize(), "the encoder never adds to the table");
    }

    @Test void huffmanRoundTripsEveryByte() throws HpackException {
        byte[] all = new byte[256];
        for (int i = 0; i < 256; i++) all[i] = (byte) i;
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        Huffman.encode(all, packed);
        assertEquals(Huffman.encodedLength(all), packed.size());
        byte[] out = new byte[packed.size() * 2];
        int n = Huffman.decode(packed.toByteArray(), 0, packed.size(), out);
        assertArrayEquals(all, java.util.Arrays.copyOf(out, n));
    }

    /** Damaged and random blocks end in {@link HpackException} or a list within the limits, and nothing else. */
    @Test void fuzz() throws HpackException {
        int rounds = Integer.getInteger("summer.fuzz.rounds", 200_000);
        byte[][] seeds = {hex("828684410f7777772e6578616d706c652e636f6d"), hex("828684be58086e6f2d6361636865"),
                hex("828684418cf1e3c2e5f23a6ba0ab90f4ff"), hex("3fe11f400a637573746f6d2d6b65790c637573746f6d2d76616c7565be")};
        Random random = new Random(Long.getLong("summer.fuzz.seed", 7));
        HpackDecoder decoder = new HpackDecoder(4096, 4096, 50);
        for (int round = 0; round < rounds; round++) {
            byte[] block = random.nextInt(4) == 0 ? new byte[random.nextInt(64)]
                    : java.util.Arrays.copyOf(seeds[random.nextInt(seeds.length)], 1 + random.nextInt(48));
            for (int i = random.nextInt(6); i >= 0 && block.length > 0; i--) block[random.nextInt(block.length)] = (byte) random.nextInt(256);
            try {
                int[] total = {0};
                decoder.decode(block, 0, block.length, (name, value) -> total[0] += name.length() + value.length() + 32);
                assertTrue(total[0] <= 4096);
                assertTrue(decoder.tableSize() <= 4096);
            } catch (HpackException e) {
                decoder = new HpackDecoder(4096, 4096, 50);   // a connection ends here
            }
        }
    }
}
