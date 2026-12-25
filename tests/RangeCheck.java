package cc.duo.torrent;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Exercise the APK's actual Kotlin JNI declarations against a host build. */
public final class RangeCheck {
    private static final int BLOCK = 16384;
    private static final Native API = Native.INSTANCE;

    public static void main(String[] args) {
        long size = 8 * BLOCK + 219;
        long pointer = API.create(size, BLOCK * 2, new byte[]{1, 0, 1, 0, 0},
                0, new byte[20], new byte[40], 1, false, 0);
        try {
            long[] first = API.reserve(pointer, BLOCK * 8);
            assert Arrays.equals(first, new long[]{2 * BLOCK, 4 * BLOCK - 1});
            assert API.reserve(pointer, BLOCK) == null;
            assert !API.accept(pointer, new byte[1]);
            assert API.accept(pointer, new byte[BLOCK]);
            API.cancelRange(pointer);
            assert !API.accept(pointer, new byte[BLOCK]);
            assert Arrays.equals(API.reserve(pointer, BLOCK * 8), new long[]{3 * BLOCK, 4 * BLOCK - 1});
            byte[] pattern = new byte[BLOCK];
            Arrays.fill(pattern, (byte) 42);
            assert API.accept(pointer, pattern);
            long[] part = API.step(pointer, 0, 0, new byte[0]);
            assert part[6] == 1 && part[5] == 1 && part[1] == 2 * BLOCK;
            ByteBuffer data = API.buffer(pointer, 1);
            assert data.isDirect() && data.get(0) == 0 && data.get(BLOCK) == 42;
            API.finish(pointer, 1, true);
            assert Arrays.equals(API.reserve(pointer, BLOCK * 8), new long[]{6 * BLOCK, size - 1});
            assert API.accept(pointer, pattern);
            assert API.accept(pointer, pattern);
            assert API.accept(pointer, new byte[219]);
            assert !API.accept(pointer, new byte[219]);
            for (int i = 3; i <= 4; i++) {
                long[] stats = API.step(pointer, 0, 0, new byte[0]);
                assert stats[6] == i && stats[0] == 0 && stats[1] == BLOCK * 4 + 219;
                assert stats[4] == 5 * BLOCK + 219 && stats[12] == stats[4];
                API.finish(pointer, i, true);
            }
            assert API.reserve(pointer, BLOCK) == null;
            System.out.println("JNI range check OK: resume, holes, cancellation, ownership, counters and tail");
        } finally {
            API.close(pointer);
        }
    }
}
