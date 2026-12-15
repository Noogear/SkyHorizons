package dev.skyhorizons.stream;

import net.minecraft.server.level.ChunkTrackingView;

import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;

import java.util.Arrays;
import java.util.Comparator;

// Caches cylindrical, ring-first, movement-direction-biased chunk offset tables (stationary + 8 compass directions).
public final class ChunkOrder {
    private static final int MAX_RADIUS = 96;
    private static final int MAX_CACHED = 32;
    private static final int[] DIR_X = {0, 1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DIR_Z = {0, 0, 1, 1, 1, 0, -1, -1, -1};
    private static final Int2ObjectLinkedOpenHashMap<long[]> CACHE = new Int2ObjectLinkedOpenHashMap<>(16, 0.75f);

    private record Offset(int x, int z) {
        int distSq() { return x * x + z * z; }
        int ring() { return circleRing(x, z); }
    }

    // Discrete Euclidean circle of radius R + 0.5: x^2 + z^2 <= R^2 + R.
    // Guarantees |dx| <= R and |dz| <= R while eliminating ~21.5% corner chunks vs square radius.
    static boolean within(int dx, int dz, int radius) {
        if (radius < 0) return false;
        long lx = dx, lz = dz;
        return lx * lx + lz * lz <= (long) radius * radius + radius;
    }

    // Exact match for Moonrise RegionizedPlayerChunkLoader.wantChunkSent(dx, dz, sendViewDistance):
    // max(|dx|, |dz|) <= R + 1 && ChunkTrackingView.isWithinDistance(0, 0, R, dx, dz, true).
    static boolean inNativeRange(int dx, int dz, int nativeRadius) {
        if (nativeRadius <= 0) return false;
        int limit = nativeRadius + 1;
        return Math.abs(dx) <= limit && Math.abs(dz) <= limit
            && ChunkTrackingView.isWithinDistance(0, 0, nativeRadius, dx, dz, true);
    }

    // Exact smallest integer radius R >= 0 such that within(dx, dz, R) is true.
    static int circleRing(int dx, int dz) {
        long distSq = (long) dx * dx + (long) dz * dz;
        int r = (int) Math.sqrt(distSq);
        if (distSq > (long) r * r + r) r++;
        return r;
    }

    // Returns the first index in an offsets(radius, dir) array strictly outside the cylindrical inner radius.
    public static int startCursor(long[] offsets, int innerRadius) {
        if (innerRadius < 0 || offsets.length == 0) return 0;
        int lo = 0, hi = offsets.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            long off = offsets[mid];
            if (within((int) off, (int) (off >> 32), innerRadius)) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    public static int direction(double dx, double dz) {
        if (!Double.isFinite(dx) || !Double.isFinite(dz) || dx * dx + dz * dz < 1e-6) return 0;
        int sector = (int) Math.floor(Math.atan2(dz, dx) * 4.0 / Math.PI + 0.5);
        return Math.floorMod(sector, 8) + 1;
    }

    public static synchronized long[] offsets(int radius, int direction) {
        if (radius < 0 || radius > MAX_RADIUS || direction < 0 || direction > 8)
            throw new IllegalArgumentException("Invalid radius or direction: " + radius + ", " + direction);
        int key = radius * 9 + direction;
        long[] cached = CACHE.getAndMoveToLast(key);
        if (cached != null) return cached;

        int width = radius * 2 + 1;
        Offset[] temp = new Offset[width * width];
        int count = 0;
        for (int z = -radius; z <= radius; z++) {
            for (int x = -radius; x <= radius; x++) {
                if (within(x, z, radius)) temp[count++] = new Offset(x, z);
            }
        }
        Offset[] offsets = count == temp.length ? temp : Arrays.copyOf(temp, count);
        int dx = DIR_X[direction], dz = DIR_Z[direction];
        Comparator<Offset> comparator = Comparator.comparingInt(Offset::ring);
        if (direction != 0) {
            comparator = comparator.thenComparingInt(o -> -(o.x * dx + o.z * dz));
        }
        comparator = comparator.thenComparingInt(Offset::distSq)
            .thenComparingInt(Offset::z)
            .thenComparingInt(Offset::x);
        Arrays.sort(offsets, comparator);

        long[] packed = new long[offsets.length];
        for (int i = 0; i < offsets.length; i++) packed[i] = HorizonPacer.key(offsets[i].x, offsets[i].z);
        if (CACHE.size() >= MAX_CACHED) CACHE.removeFirst();
        CACHE.put(key, packed);
        return packed;
    }
}
