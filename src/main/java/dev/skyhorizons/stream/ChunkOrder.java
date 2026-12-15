package dev.skyhorizons.stream;

import net.minecraft.server.level.ChunkTrackingView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicReferenceArray;

// Wait-free flat tables of cylindrical, ring-first, movement-direction-biased chunk offsets
// and symmetric O(R) single-step crescent difference tables for incremental load/unload.
public final class ChunkOrder {
    public static final int MAX_RADIUS = 96;
    public static final int UNLOAD_MARGIN = 1;
    private static final int MAX_TABLE_RADIUS = MAX_RADIUS + UNLOAD_MARGIN;
    private static final int MAX_NATIVE_RADIUS = 32;
    private static final int DIRECTIONS = 9;
    private static final int STEP_DIRECTIONS = 8;
    private static final int[] DIR_X = {0, 1, 1, 0, -1, -1, -1, 0, 1};
    private static final int[] DIR_Z = {0, 0, 1, 1, 1, 0, -1, -1, -1};
    private static final long[] EMPTY = new long[0];

    private static final AtomicReferenceArray<long[]> CACHE =
        new AtomicReferenceArray<>((MAX_RADIUS + 1) * DIRECTIONS);
    private static final AtomicReferenceArray<long[]> ENTER_CACHE =
        new AtomicReferenceArray<>((MAX_TABLE_RADIUS + 1) * STEP_DIRECTIONS);
    private static final AtomicReferenceArray<long[]> NATIVE_EXIT_CACHE =
        new AtomicReferenceArray<>((MAX_NATIVE_RADIUS + 1) * STEP_DIRECTIONS);

    private record Offset(int x, int z) {
        int distSq() { return x * x + z * z; }
        int ring() { return circleRing(x, z); }
    }

    private ChunkOrder() {}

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

    private static int stepIndex(int stepX, int stepZ) {
        if (stepX < -1 || stepX > 1 || stepZ < -1 || stepZ > 1 || (stepX == 0 && stepZ == 0)) {
            throw new IllegalArgumentException("Invalid unit step: " + stepX + ", " + stepZ);
        }
        int raw = (stepX + 1) * 3 + (stepZ + 1);
        return raw > 4 ? raw - 1 : raw;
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

    public static long[] offsets(int radius, int direction) {
        if (radius < 0 || radius > MAX_RADIUS || direction < 0 || direction >= DIRECTIONS)
            throw new IllegalArgumentException("Invalid radius or direction: " + radius + ", " + direction);
        int key = radius * DIRECTIONS + direction;
        long[] cached = CACHE.get(key);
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
        return CACHE.compareAndSet(key, null, packed) ? packed : CACHE.get(key);
    }

    // Offsets relative to the NEW center (x1, z1) that entered within(..., radius) on step (stepX, stepZ):
    //   within(ox, oz, radius) && !within(ox + stepX, oz + stepZ, radius)
    // By symmetry, enterOffsets(radius, -stepX, -stepZ) gives the exact offsets relative to the OLD center
    // (x0, z0) that exited within(..., radius) on step (stepX, stepZ).
    public static long[] enterOffsets(int radius, int stepX, int stepZ) {
        if (radius < 0) return EMPTY;
        if (radius > MAX_TABLE_RADIUS) {
            throw new IllegalArgumentException("Invalid crescent radius: " + radius);
        }
        int idx = stepIndex(stepX, stepZ);
        int key = radius * STEP_DIRECTIONS + idx;
        long[] cached = ENTER_CACHE.get(key);
        if (cached != null) return cached;

        ArrayList<Offset> list = new ArrayList<>(radius * 4 + 8);
        for (int z = -radius; z <= radius; z++) {
            for (int x = -radius; x <= radius; x++) {
                if (within(x, z, radius) && !within(x + stepX, z + stepZ, radius)) {
                    list.add(new Offset(x, z));
                }
            }
        }
        list.sort(Comparator.comparingInt(Offset::distSq)
            .thenComparingInt(Offset::z)
            .thenComparingInt(Offset::x));
        long[] packed = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Offset o = list.get(i);
            packed[i] = HorizonPacer.key(o.x, o.z);
        }
        return ENTER_CACHE.compareAndSet(key, null, packed) ? packed : ENTER_CACHE.get(key);
    }

    // Offsets relative to the OLD center (x0, z0) that just exited Moonrise's native send range on step (stepX, stepZ):
    //   inNativeRange(ox, oz, nativeRadius) && !inNativeRange(ox - stepX, oz - stepZ, nativeRadius)
    public static long[] nativeExitOffsets(int nativeRadius, int stepX, int stepZ) {
        if (nativeRadius <= 0) return EMPTY;
        int idx = stepIndex(stepX, stepZ);
        if (nativeRadius <= MAX_NATIVE_RADIUS) {
            int key = nativeRadius * STEP_DIRECTIONS + idx;
            long[] cached = NATIVE_EXIT_CACHE.get(key);
            if (cached != null) return cached;
            long[] packed = computeNativeExit(nativeRadius, stepX, stepZ);
            return NATIVE_EXIT_CACHE.compareAndSet(key, null, packed) ? packed : NATIVE_EXIT_CACHE.get(key);
        }
        return computeNativeExit(nativeRadius, stepX, stepZ);
    }

    private static long[] computeNativeExit(int nativeRadius, int stepX, int stepZ) {
        int limit = nativeRadius + 1;
        ArrayList<Offset> list = new ArrayList<>(limit * 4 + 8);
        for (int z = -limit; z <= limit; z++) {
            for (int x = -limit; x <= limit; x++) {
                if (inNativeRange(x, z, nativeRadius) && !inNativeRange(x - stepX, z - stepZ, nativeRadius)) {
                    list.add(new Offset(x, z));
                }
            }
        }
        list.sort(Comparator.comparingInt(Offset::distSq)
            .thenComparingInt(Offset::z)
            .thenComparingInt(Offset::x));
        long[] packed = new long[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Offset o = list.get(i);
            packed[i] = HorizonPacer.key(o.x, o.z);
        }
        return packed;
    }
}
