package dev.skyhorizons.codec;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.VarInt;

/**
 * Direct Minecraft protocol bit-packing and buried-voxel occlusion utilities for flat {@code byte[]}
 * chunk sections and projected 4x4 biomes. Keeps all wire bit-layout logic strictly in L2 {@code codec}.
 */
public final class FlatSectionEncoder {
    private FlatSectionEncoder() {}

    /**
     * Computes interior 6-neighbor buried-occlusion ceilings ({@code min(self, N, S, W, E) - subtract})
     * across {@code x, z in [1..14]} and returns the maximum ceiling Y across all interior columns.
     */
    public static int computeOccludeEnvelope(int[] heights, int subtract, int[] occludeTopY) {
        int maxOccludeY = Integer.MIN_VALUE;
        for (int z = 1; z < 15; z++) {
            int row = z << 4;
            for (int x = 1; x < 15; x++) {
                int col = row | x;
                int minNb = heights[col];
                int n = heights[col - 16]; if (n < minNb) minNb = n;
                int s = heights[col + 16]; if (s < minNb) minNb = s;
                int w = heights[col - 1];  if (w < minNb) minNb = w;
                int e = heights[col + 1];  if (e < minNb) minNb = e;
                int top = minNb - subtract;
                occludeTopY[col] = top;
                if (top > maxOccludeY) maxOccludeY = top;
            }
        }
        return maxOccludeY;
    }

    /** Returns {@code true} iff no voxel in the 4096-entry flat section is air ({@code 0}) or {@code fluidId}. */
    public static boolean sectionHasNoAirOrFluid(byte[] mat, int secOff, byte fluidId) {
        for (int i = 0; i < 4096; i++) {
            byte m = mat[secOff + i];
            if (m == 0 || m == fluidId) return false;
        }
        return true;
    }

    /** Fused single pass: buried 6-neighbor occlusion to {@code fillerId} + 4096-entry histogram count. */
    public static void occludeAndCountSection(
        byte[] mat, int secOff, int secBottomY, int[] occludeTopY, int maxOccludeY,
        boolean[] buriable, byte fillerId, int[] counts
    ) {
        int filler = fillerId & 0xFF;
        int occLayers = Math.min(16, maxOccludeY - secBottomY);
        for (int ly = 0; ly < occLayers; ly++) {
            int y = secBottomY + ly;
            int lyOff = secOff + (ly << 8);
            for (int x = 0; x < 16; x++) counts[mat[lyOff | x] & 0xFF]++;
            for (int z = 1; z < 15; z++) {
                int colBase = z << 4;
                int zOff = lyOff | colBase;
                counts[mat[zOff] & 0xFF]++;
                for (int x = 1; x < 15; x++) {
                    int m = mat[zOff | x] & 0xFF;
                    if (m != filler && y < occludeTopY[colBase | x] && buriable[m]) {
                        mat[zOff | x] = fillerId;
                        counts[filler]++;
                    } else {
                        counts[m]++;
                    }
                }
                counts[mat[zOff | 15] & 0xFF]++;
            }
            int lastRow = lyOff | 240;
            for (int x = 0; x < 16; x++) counts[mat[lastRow | x] & 0xFF]++;
        }
        for (int i = occLayers << 8; i < 4096; i++) {
            counts[mat[secOff + i] & 0xFF]++;
        }
    }

    /** Pre-encodes a 0-bit single-value biome {@code PalettedContainer} wire fragment. */
    public static byte[] encodeSingleBiomeWire(int biomeRegistryId) {
        byte[] wire = new byte[1 + VarInt.getByteSize(biomeRegistryId)];
        wire[0] = 0;
        int pos = 1, v = biomeRegistryId;
        while ((v & ~0x7F) != 0) {
            wire[pos++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        wire[pos] = (byte) v;
        return wire;
    }

    /**
     * Direct protocol serialization of a 16x16x16 flat block section matching {@code LevelChunkSection.write}
     * bit-for-bit: {@code short nonEmpty, short fluid, byte bits, palette, fixed-size big-endian longs}.
     */
    public static void writeSectionBlocks(
        ByteBuf out, byte[] mat, int secOff,
        int[] globalIds, boolean[] isFluid, int matCount,
        int[] counts, int[] order, int[] remap
    ) {
        int nonEmpty = 4096 - counts[0];
        int fluidCount = 0;
        int active = 0;
        for (int m = 0; m < matCount; m++) {
            int c = counts[m];
            if (c > 0) {
                order[active++] = m;
                if (isFluid[m]) fluidCount += c;
            }
        }

        out.writeShort(nonEmpty);
        out.writeShort(fluidCount);

        if (active <= 1) {
            out.writeByte(0);
            VarInt.write(out, globalIds[active == 0 ? 0 : order[0]]);
            return;
        }

        for (int i = 1; i < active; i++) {
            int key = order[i], keyCount = counts[key], j = i - 1;
            while (j >= 0 && counts[order[j]] < keyCount) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(active - 1));
        out.writeByte(bits);
        VarInt.write(out, active);
        for (int k = 0; k < active; k++) {
            int m = order[k];
            VarInt.write(out, globalIds[m]);
            remap[m] = k;
        }

        if (bits == 4) {
            for (int i = 0; i < 4096; i += 16) {
                int p = secOff + i;
                long word = ((long) remap[mat[p] & 0xFF])
                    | (((long) remap[mat[p + 1] & 0xFF]) << 4)
                    | (((long) remap[mat[p + 2] & 0xFF]) << 8)
                    | (((long) remap[mat[p + 3] & 0xFF]) << 12)
                    | (((long) remap[mat[p + 4] & 0xFF]) << 16)
                    | (((long) remap[mat[p + 5] & 0xFF]) << 20)
                    | (((long) remap[mat[p + 6] & 0xFF]) << 24)
                    | (((long) remap[mat[p + 7] & 0xFF]) << 28)
                    | (((long) remap[mat[p + 8] & 0xFF]) << 32)
                    | (((long) remap[mat[p + 9] & 0xFF]) << 36)
                    | (((long) remap[mat[p + 10] & 0xFF]) << 40)
                    | (((long) remap[mat[p + 11] & 0xFF]) << 44)
                    | (((long) remap[mat[p + 12] & 0xFF]) << 48)
                    | (((long) remap[mat[p + 13] & 0xFF]) << 52)
                    | (((long) remap[mat[p + 14] & 0xFF]) << 56)
                    | (((long) remap[mat[p + 15] & 0xFF]) << 60);
                out.writeLong(word);
            }
            return;
        }

        int valuesPerLong = 64 / bits;
        int totalLongs = (4096 + valuesPerLong - 1) / valuesPerLong;
        int idx = 0;
        for (int w = 0; w < totalLongs; w++) {
            long word = 0L;
            int end = Math.min(4096, idx + valuesPerLong);
            for (int sh = 0; idx < end; idx++, sh += bits) {
                word |= ((long) remap[mat[secOff + idx] & 0xFF]) << sh;
            }
            out.writeLong(word);
        }
    }

    /** Direct protocol serialization of a vertically projected 4x4 biome grid (<=8 unique biomes, 0-3 bits). */
    public static void writeProjectedBiomes(
        ByteBuf out, int[] biomeIds16, int[] uniqueIds, int uniqueCount, int[] slot16Scratch
    ) {
        if (uniqueCount <= 1) {
            out.writeByte(0);
            VarInt.write(out, uniqueIds[0]);
            return;
        }
        int bits = uniqueCount <= 2 ? 1 : (uniqueCount <= 4 ? 2 : 3);
        out.writeByte(bits);
        VarInt.write(out, uniqueCount);
        for (int i = 0; i < uniqueCount; i++) VarInt.write(out, uniqueIds[i]);
        for (int q = 0; q < 16; q++) {
            int id = biomeIds16[q];
            int slot = 0;
            for (int u = 0; u < uniqueCount; u++) {
                if (uniqueIds[u] == id) { slot = u; break; }
            }
            slot16Scratch[q] = slot;
        }
        int valuesPerLong = 64 / bits;
        int totalLongs = (64 + valuesPerLong - 1) / valuesPerLong;
        int idx = 0;
        for (int w = 0; w < totalLongs; w++) {
            long word = 0L;
            int end = Math.min(64, idx + valuesPerLong);
            for (int sh = 0; idx < end; idx++, sh += bits) {
                word |= ((long) slot16Scratch[idx & 15]) << sh;
            }
            out.writeLong(word);
        }
    }
}
