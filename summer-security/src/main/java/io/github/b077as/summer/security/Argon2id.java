package io.github.b077as.summer.security;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/** argon2id version 1.3 (RFC 9106). Lanes are filled one after another: more lanes cost no extra threads. */
final class Argon2id {
    private static final VarHandle LONGS = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final int WORDS = 128;   // one block is 1 KiB
    private static final int SLICES = 4;

    private final long[] memory;
    private final int lanes;
    private final int laneLength;
    private final int segmentLength;
    private final int passes;
    private final long[] r = new long[WORDS];
    private final long[] z = new long[WORDS];

    private Argon2id(int memoryKib, int passes, int lanes) {
        this.lanes = lanes;
        this.passes = passes;
        this.segmentLength = memoryKib / (SLICES * lanes);
        this.laneLength = segmentLength * SLICES;
        this.memory = new long[laneLength * lanes * WORDS];
    }

    static byte[] hash(byte[] password, byte[] salt, byte[] secret, byte[] data, int memoryKib, int passes, int lanes, int length) {
        if (lanes < 1 || passes < 1 || length < 4 || memoryKib < 8 * lanes) throw new IllegalArgumentException("argon2id parameters out of range");
        byte[] h0 = Blake2b.hash(64, le(lanes), le(length), le(memoryKib), le(passes), le(0x13), le(2),
                le(password.length), password, le(salt.length), salt, le(secret.length), secret, le(data.length), data);
        Argon2id a = new Argon2id(memoryKib, passes, lanes);
        for (int lane = 0; lane < lanes; lane++) {
            for (int i = 0; i < 2; i++) a.load(lane * a.laneLength + i, variable(1024, h0, le(i), le(lane)));
        }
        for (int pass = 0; pass < passes; pass++) {
            for (int slice = 0; slice < SLICES; slice++) {
                for (int lane = 0; lane < lanes; lane++) a.segment(pass, slice, lane);
            }
        }
        byte[] last = new byte[1024];
        for (int word = 0; word < WORDS; word++) {
            long x = 0;
            for (int lane = 0; lane < lanes; lane++) x ^= a.memory[((lane + 1) * a.laneLength - 1) * WORDS + word];
            LONGS.set(last, word * 8, x);
        }
        return variable(length, last);
    }

    private void segment(int pass, int slice, int lane) {
        // the first half of the first pass picks its references without looking at the password (the "i" in "id")
        boolean independent = pass == 0 && slice < SLICES / 2;
        long[] input = null;
        long[] addresses = null;
        if (independent) {
            input = new long[WORDS];
            addresses = new long[WORDS];
            input[0] = pass;
            input[1] = lane;
            input[2] = slice;
            input[3] = (long) laneLength * lanes;
            input[4] = passes;
            input[5] = 2;
        }
        int start = pass == 0 && slice == 0 ? 2 : 0;
        for (int i = start; i < segmentLength; i++) {
            int at = slice * segmentLength + i;
            int current = lane * laneLength + at;
            int previous = at == 0 ? current + laneLength - 1 : current - 1;
            long pseudo;
            if (independent) {
                if (i == start || i % WORDS == 0) {
                    input[6] = i / WORDS + 1;
                    long[] zero = new long[WORDS];
                    long[] once = new long[WORDS];
                    compress(zero, 0, input, 0, once, 0, false);
                    compress(zero, 0, once, 0, addresses, 0, false);
                }
                pseudo = addresses[i % WORDS];
            } else {
                pseudo = memory[previous * WORDS];
            }
            int referenceLane = pass == 0 && slice == 0 ? lane : (int) ((pseudo >>> 32) % lanes);
            int reference = referenceLane * laneLength + position(pass, slice, i, referenceLane == lane, pseudo & 0xffffffffL);
            compress(memory, previous * WORDS, memory, reference * WORDS, memory, current * WORDS, pass > 0);
        }
    }

    private int position(int pass, int slice, int index, boolean sameLane, long j1) {
        int done = pass == 0 ? slice * segmentLength : laneLength - segmentLength;
        int area = sameLane ? done + index - 1 : done - (index == 0 ? 1 : 0);
        long x = (j1 * j1) >>> 32;
        long relative = area - 1 - ((area * x) >>> 32);
        int first = pass == 0 || slice == SLICES - 1 ? 0 : (slice + 1) * segmentLength;
        return (int) ((first + relative) % laneLength);
    }

    private void compress(long[] x, int xAt, long[] y, int yAt, long[] out, int outAt, boolean keep) {
        for (int i = 0; i < WORDS; i++) r[i] = z[i] = x[xAt + i] ^ y[yAt + i];
        for (int i = 0; i < WORDS; i += 16) {
            round(i, i + 1, i + 2, i + 3, i + 4, i + 5, i + 6, i + 7, i + 8, i + 9, i + 10, i + 11, i + 12, i + 13, i + 14, i + 15);
        }
        for (int i = 0; i < 16; i += 2) {
            round(i, i + 1, i + 16, i + 17, i + 32, i + 33, i + 48, i + 49, i + 64, i + 65, i + 80, i + 81, i + 96, i + 97, i + 112, i + 113);
        }
        for (int i = 0; i < WORDS; i++) out[outAt + i] = (keep ? out[outAt + i] : 0) ^ r[i] ^ z[i];
    }

    private void round(int v0, int v1, int v2, int v3, int v4, int v5, int v6, int v7,
                       int v8, int v9, int v10, int v11, int v12, int v13, int v14, int v15) {
        mix(v0, v4, v8, v12);
        mix(v1, v5, v9, v13);
        mix(v2, v6, v10, v14);
        mix(v3, v7, v11, v15);
        mix(v0, v5, v10, v15);
        mix(v1, v6, v11, v12);
        mix(v2, v7, v8, v13);
        mix(v3, v4, v9, v14);
    }

    private void mix(int a, int b, int c, int d) {
        z[a] = blend(z[a], z[b]);
        z[d] = Long.rotateRight(z[d] ^ z[a], 32);
        z[c] = blend(z[c], z[d]);
        z[b] = Long.rotateRight(z[b] ^ z[c], 24);
        z[a] = blend(z[a], z[b]);
        z[d] = Long.rotateRight(z[d] ^ z[a], 16);
        z[c] = blend(z[c], z[d]);
        z[b] = Long.rotateRight(z[b] ^ z[c], 63);
    }

    private static long blend(long x, long y) { return x + y + 2 * (x & 0xffffffffL) * (y & 0xffffffffL); }

    private void load(int block, byte[] bytes) {
        for (int i = 0; i < WORDS; i++) memory[block * WORDS + i] = (long) LONGS.get(bytes, i * 8);
    }

    /** The variable length hash H' of section 3.3. */
    private static byte[] variable(int length, byte[]... parts) {
        byte[][] all = new byte[parts.length + 1][];
        all[0] = le(length);
        System.arraycopy(parts, 0, all, 1, parts.length);
        if (length <= 64) return Blake2b.hash(length, all);
        byte[] out = new byte[length];
        int halves = (length + 31) / 32 - 2;
        byte[] v = Blake2b.hash(64, all);
        System.arraycopy(v, 0, out, 0, 32);
        for (int i = 1; i < halves; i++) {
            v = Blake2b.hash(64, v);
            System.arraycopy(v, 0, out, i * 32, 32);
        }
        v = Blake2b.hash(length - 32 * halves, v);
        System.arraycopy(v, 0, out, halves * 32, v.length);
        return out;
    }

    private static byte[] le(int value) {
        return new byte[]{(byte) value, (byte) (value >>> 8), (byte) (value >>> 16), (byte) (value >>> 24)};
    }
}
