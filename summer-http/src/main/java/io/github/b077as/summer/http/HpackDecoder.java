package io.github.b077as.summer.http;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Decodes the header blocks of one connection, in the order they arrive (RFC 7541). Strings are ISO-8859-1, as in
 * {@link Headers}. Whether a name or value is allowed in HTTP is not decided here.
 * <p>
 * Both limits are on the DECODED list, so a few bytes that refer to a large table entry over and over are stopped.
 */
final class HpackDecoder {
    @FunctionalInterface
    interface Sink {
        void field(String name, String value);
    }

    private record Entry(String name, String value) {
        int size() { return name.length() + value.length() + 32; }
    }

    private final ArrayList<Entry> dynamic = new ArrayList<>();   // oldest first
    private final int settingsTableSize;
    private final int maxListSize;
    private final int maxFields;
    private int tableSize;
    private int tableLimit;

    private byte[] block;
    private int at;
    private int end;

    HpackDecoder(int tableSize, int maxListSize, int maxFields) {
        this.settingsTableSize = tableSize;
        this.tableLimit = tableSize;
        this.maxListSize = maxListSize;
        this.maxFields = maxFields;
    }

    /** Octets in the dynamic table, as RFC 7541 counts them. */
    int tableSize() { return tableSize; }

    void decode(byte[] data, int offset, int length, Sink sink) throws HpackException {
        block = data;
        at = offset;
        end = offset + length;
        long listSize = 0;
        int fields = 0;
        boolean sizeUpdateAllowed = true;
        while (at < end) {
            int first = block[at] & 0xff;
            Entry entry;
            if ((first & 0x80) != 0) {                       // indexed
                entry = lookup(integer(7));
            } else if ((first & 0x40) != 0) {                // literal, added to the table
                entry = literal(6);
                add(entry);
            } else if ((first & 0x20) != 0) {                // table size update
                if (!sizeUpdateAllowed) throw new HpackException("table size update after a field");
                int size = integer(5);
                if (size > settingsTableSize) throw new HpackException("table size over our setting");
                tableLimit = size;
                evict(0);
                continue;
            } else {                                         // literal, not added (0000) or never indexed (0001)
                entry = literal(4);
            }
            sizeUpdateAllowed = false;
            listSize += entry.size();
            if (listSize > maxListSize || ++fields > maxFields) throw new HpackException("header list too large", true);
            sink.field(entry.name(), entry.value());
        }
    }

    private Entry literal(int prefix) throws HpackException {
        int index = integer(prefix);
        String name = index == 0 ? string() : lookup(index).name();
        return new Entry(name, string());
    }

    private Entry lookup(int index) throws HpackException {
        if (index == 0) throw new HpackException("index 0");
        if (index <= Hpack.STATIC.length) return new Entry(Hpack.STATIC[index - 1][0], Hpack.STATIC[index - 1][1]);
        int age = index - Hpack.STATIC.length - 1;           // 0 is the newest
        if (age >= dynamic.size()) throw new HpackException("index past the table");
        return dynamic.get(dynamic.size() - 1 - age);
    }

    private void add(Entry entry) {
        evict(entry.size());
        if (entry.size() <= tableLimit) {                    // one that is too large just leaves the table empty
            dynamic.add(entry);
            tableSize += entry.size();
        }
    }

    private void evict(int room) {
        int gone = 0;
        while (gone < dynamic.size() && tableSize + room > tableLimit) tableSize -= dynamic.get(gone++).size();
        if (gone > 0) dynamic.subList(0, gone).clear();
    }

    private int integer(int prefix) throws HpackException {
        int mask = (1 << prefix) - 1;
        int value = next() & mask;
        if (value < mask) return value;
        // four more bytes hold anything up to 2^28, far past every limit here; more would overflow or be padding
        for (int shift = 0; shift < 28; shift += 7) {
            int b = next();
            value += (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new HpackException("integer too long");
    }

    private int next() throws HpackException {
        if (at >= end) throw new HpackException("header block ends too early");
        return block[at++] & 0xff;
    }

    private String string() throws HpackException {
        if (at >= end) throw new HpackException("header block ends too early");
        boolean huffman = (block[at] & 0x80) != 0;
        int length = integer(7);
        if (length > end - at) throw new HpackException("string longer than the block");
        if (length > maxListSize) throw new HpackException("header list too large", true);
        int from = at;
        at += length;
        if (!huffman) return new String(block, from, length, StandardCharsets.ISO_8859_1);
        byte[] out = new byte[length * 2];
        int n = Huffman.decode(block, from, length, out);
        return new String(out, 0, n, StandardCharsets.ISO_8859_1);
    }
}
