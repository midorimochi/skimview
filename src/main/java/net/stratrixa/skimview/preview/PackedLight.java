package net.stratrixa.skimview.preview;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * The light of a section (2048 bytes, 4 bits per block) in less room: light hardly changes from one row of 16 blocks to
 * the next. A bit per row says whether it differs from the one before it (32 bytes), then come the rows that do. Where
 * that would not be smaller, and for a section that shares its array with others, it is the light itself.
 */
final class PackedLight {
    static final int SIZE = 2048;
    private static final int ROWS = SIZE / 8;
    private static final int HEAD = ROWS / 8;
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private PackedLight() {}

    static byte[] pack(byte[] light) {
        if (light == PreviewLight.BRIGHT) {
            return light;
        }
        int n = 0;
        long last = 0L;
        for (int i = 0; i < SIZE; i += 8) {
            long l = (long) LONG.get(light, i);
            if (l != last) {
                n++;
                last = l;
            }
        }
        int size = HEAD + n * 8;
        if (size >= SIZE) {
            return light;
        }
        byte[] out = new byte[size];
        int at = HEAD;
        last = 0L;
        for (int row = 0; row < ROWS; row++) {
            long l = (long) LONG.get(light, row * 8);
            if (l != last) {
                out[row >> 3] |= (byte) (1 << (row & 7));
                LONG.set(out, at, l);
                at += 8;
                last = l;
            }
        }
        return out;
    }

    static byte[] unpack(byte[] packed) {
        return unpack(packed, new byte[SIZE]);
    }

    /** @return the light: {@code to}, or {@code packed} if that is it already. Not to be changed. */
    static byte[] unpack(byte[] packed, byte[] to) {
        if (packed.length == SIZE) {
            return packed;
        }
        int at = HEAD;
        long last = 0L;
        for (int row = 0; row < ROWS; row++) {
            if ((packed[row >> 3] >> (row & 7) & 1) != 0) {
                last = (long) LONG.get(packed, at);
                at += 8;
            }
            LONG.set(to, row * 8, last);
        }
        return to;
    }
}
