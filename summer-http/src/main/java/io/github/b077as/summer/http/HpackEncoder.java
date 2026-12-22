package io.github.b077as.summer.http;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Encodes response headers. It refers to the static table only and adds nothing to the peer's dynamic table: a little
 * larger on the wire, but with no state to keep in step, and a secret can never be guessed from how well it compresses.
 */
final class HpackEncoder {
    private HpackEncoder() { }

    /** Name to the 1-based index of its first entry in the static table. */
    private static final Map<String, Integer> FIRST = new HashMap<>();

    static {
        for (int i = Hpack.STATIC.length; i > 0; i--) FIRST.put(Hpack.STATIC[i - 1][0], i);
    }

    static void field(ByteArrayOutputStream out, String name, String value) {
        int nameIndex = FIRST.getOrDefault(name, 0);
        // entries of one name sit next to each other in the table
        for (int i = nameIndex - 1; i >= 0 && i < Hpack.STATIC.length && Hpack.STATIC[i][0].equals(name); i++) {
            if (Hpack.STATIC[i][1].equals(value)) {
                integer(out, 0x80, 7, i + 1);
                return;
            }
        }
        // "never indexed" tells intermediaries not to put these in a table of theirs either
        boolean sensitive = name.equals("set-cookie") || name.equals("authorization") || name.equals("cookie");
        integer(out, sensitive ? 0x10 : 0x00, 4, nameIndex);
        if (nameIndex == 0) string(out, name);
        string(out, value);
    }

    private static void string(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        int packed = Huffman.encodedLength(bytes);
        if (packed < bytes.length) {
            integer(out, 0x80, 7, packed);
            Huffman.encode(bytes, out);
        } else {
            integer(out, 0x00, 7, bytes.length);
            out.writeBytes(bytes);
        }
    }

    private static void integer(ByteArrayOutputStream out, int pattern, int prefix, int value) {
        int mask = (1 << prefix) - 1;
        if (value < mask) {
            out.write(pattern | value);
            return;
        }
        out.write(pattern | mask);
        for (value -= mask; value >= 0x80; value >>>= 7) out.write(value & 0x7f | 0x80);
        out.write(value);
    }
}
