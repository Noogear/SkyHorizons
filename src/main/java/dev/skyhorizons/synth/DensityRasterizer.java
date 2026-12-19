package dev.skyhorizons.synth;

import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.MacroDensitySampler;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;

/**
 * Pure stateless trilinear density rasterizer converting a 4x4 chunk {@link MacroDensitySampler.TileData}
 * coarse 3D density grid into either a 1x1 flat columnar {@code byte[] mat} buffer or directly into a
 * fallback {@link ProtoChunk} (bypassing Mojang's 3D {@code doFill} noise pass).
 */
final class DensityRasterizer {
    private static final class ProtoScratch {
        byte[] mat = new byte[128 << 8];
        final int[] surfaceY = new int[256];
        final int[] solidTopY = new int[256];

        void ensureMat(int height) {
            int needed = height << 8;
            if (mat.length < needed) mat = new byte[needed];
        }
    }

    private static final ScratchPool<ProtoScratch> PROTO_SCRATCH = ScratchPool.of(ProtoScratch::new);

    private DensityRasterizer() {}

    /**
     * Populates {@code proto} sections and primes {@code WORLD_SURFACE_WG} / {@code OCEAN_FLOOR_WG}
     * directly from a cached 4x4 {@link MacroDensitySampler.TileData}, enabling MC 26.3 fallback chunks
     * to run {@code MaterialSystem.buildSurface} without re-evaluating 3D noise ({@code doFill}).
     */
    static void rasterizeIntoProto(
        int cx, int cz, MacroDensitySampler.TileData tile, ProtoChunk proto,
        PalettedContainerFactory containerFactory, BlockState defaultBlock, BlockState defaultFluid, int seaLevel
    ) {
        int bandMinY = proto.getMinY();
        int bandHeight = proto.getHeight();
        int bandMaxY = bandMinY + bandHeight;
        int tileMinY = tile.bandMinY;
        int tileMaxY = tile.bandMaxY;
        int tileHeight = tileMaxY - tileMinY;

        ProtoScratch ps = PROTO_SCRATCH.get();
        ps.ensureMat(tileHeight);
        byte[] mat = ps.mat;
        int[] surfaceY = ps.surfaceY;
        int[] solidTopY = ps.solidTopY;
        Arrays.fill(surfaceY, tileMinY);
        Arrays.fill(solidTopY, tileMinY - 1);

        rasterizeChunk(cx, cz, tile, mat, surfaceY, solidTopY, tileMinY, tileMaxY, seaLevel);

        LevelChunkSection[] sections = proto.getSections();
        int secCount = sections.length;
        for (int si = 0; si < secCount; si++) {
            int secBottomY = bandMinY + (si << 4);
            if (secBottomY < tileMinY || secBottomY >= tileMaxY) continue;
            int secOff = (secBottomY - tileMinY) << 8;

            boolean anyAir = false, anyStone = false, anyFluid = false;
            for (int i = 0; i < 4096; i++) {
                byte m = mat[secOff + i];
                if (m == FlatSurfacePalette.MAT_AIR) anyAir = true;
                else if (m == FlatSurfacePalette.MAT_STONE) anyStone = true;
                else anyFluid = true;
            }
            if (!anyStone && !anyFluid) continue;

            LevelChunkSection sec = sections[si];
            if (!anyAir && !anyFluid && sec.getBiomes() instanceof PalettedContainer<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>> biomes) {
                LevelChunkSection filled = new LevelChunkSection(
                    new PalettedContainer<>(defaultBlock, containerFactory.blockStatesStrategy()),
                    biomes
                );
                filled.recalcBlockCounts();
                sections[si] = filled;
                continue;
            }
            PalettedContainer<BlockState> states = sec.getStates();
            for (int ly = 0; ly < 16; ly++) {
                int yOff = secOff + (ly << 8);
                for (int z = 0; z < 16; z++) {
                    int yzOff = yOff | (z << 4);
                    for (int x = 0; x < 16; x++) {
                        byte m = mat[yzOff | x];
                        if (m == FlatSurfacePalette.MAT_STONE) states.getAndSetUnchecked(x, ly, z, defaultBlock);
                        else if (m == FlatSurfacePalette.MAT_WATER) states.getAndSetUnchecked(x, ly, z, defaultFluid);
                    }
                }
            }
            sec.recalcBlockCounts();
        }

        Heightmap wsWg = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG);
        Heightmap ofWg = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG);
        for (int z = 0; z < 16; z++) {
            int row = z << 4;
            for (int x = 0; x < 16; x++) {
                int col = row | x;
                int sy = Math.min(bandMaxY, surfaceY[col]);
                if (sy > bandMinY) wsWg.update(x, sy - 1, z, defaultBlock);
                int st = Math.min(bandMaxY - 1, solidTopY[col]);
                if (st >= bandMinY) ofWg.update(x, st, z, defaultBlock);
            }
        }
    }

    /**
     * Exact 1x1 trilinear interpolation of chunk {@code (cx, cz)} from its 4x4 Macro-Tile coarse density grid
     * into {@code mat[((y - bandMinY) << 8) | (z << 4) | x]}, with sign-uniform cell fast paths.
     */
    static void rasterizeChunk(
        int cx, int cz, MacroDensitySampler.TileData tile,
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int bandMinY, int bandMaxY, int seaLevel
    ) {
        int cellXz = tile.cellSizeXz;
        int cellY = tile.cellSizeY;
        int cellsXz = 16 / cellXz;
        int cellsY = (bandMaxY - bandMinY) / cellY;
        int baseIx = (cx & 3) * cellsXz;
        int baseIz = (cz & 3) * cellsXz;
        int sizeX = tile.sizeX;
        int sizeY = tile.sizeY;
        float[] coarse = tile.coarseDensity;
        float invXz = 1.0F / cellXz;
        float invY = 1.0F / cellY;

        for (int czCell = 0; czCell < cellsXz; czCell++) {
            int iz0 = baseIz + czCell;
            int zBase = czCell * cellXz;
            int zRow0 = iz0 * sizeX;
            int zRow1 = (iz0 + 1) * sizeX;
            for (int cxCell = 0; cxCell < cellsXz; cxCell++) {
                int ix0 = baseIx + cxCell;
                int xBase = cxCell * cellXz;
                int col00 = (zRow0 + ix0) * sizeY;
                int col10 = (zRow0 + ix0 + 1) * sizeY;
                int col01 = (zRow1 + ix0) * sizeY;
                int col11 = (zRow1 + ix0 + 1) * sizeY;

                for (int cyCell = 0; cyCell < cellsY; cyCell++) {
                    float c000 = coarse[col00 + cyCell];
                    float c010 = coarse[col00 + cyCell + 1];
                    float c100 = coarse[col10 + cyCell];
                    float c110 = coarse[col10 + cyCell + 1];
                    float c001 = coarse[col01 + cyCell];
                    float c011 = coarse[col01 + cyCell + 1];
                    float c101 = coarse[col11 + cyCell];
                    float c111 = coarse[col11 + cyCell + 1];

                    int ryBase = cyCell * cellY;
                    int wyBase = bandMinY + ryBase;
                    int wyTop = wyBase + cellY;

                    if (c000 > 0.0F && c100 > 0.0F && c010 > 0.0F && c110 > 0.0F
                        && c001 > 0.0F && c101 > 0.0F && c011 > 0.0F && c111 > 0.0F) {
                        fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) FlatSurfacePalette.MAT_STONE);
                        int topSolid = wyTop - 1;
                        for (int dz = 0; dz < cellXz; dz++) {
                            int row = (zBase + dz) << 4;
                            for (int dx = 0; dx < cellXz; dx++) {
                                int col = row | (xBase + dx);
                                if (topSolid > solidTopY[col]) solidTopY[col] = topSolid;
                                if (wyTop > surfaceY[col]) surfaceY[col] = wyTop;
                            }
                        }
                        continue;
                    }
                    if (c000 <= 0.0F && c100 <= 0.0F && c010 <= 0.0F && c110 <= 0.0F
                        && c001 <= 0.0F && c101 <= 0.0F && c011 <= 0.0F && c111 <= 0.0F) {
                        if (wyBase >= seaLevel) {
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) FlatSurfacePalette.MAT_AIR);
                        } else if (wyTop <= seaLevel) {
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, cellY, (byte) FlatSurfacePalette.MAT_WATER);
                            for (int dz = 0; dz < cellXz; dz++) {
                                int row = (zBase + dz) << 4;
                                for (int dx = 0; dx < cellXz; dx++) {
                                    int col = row | (xBase + dx);
                                    if (wyTop > surfaceY[col]) surfaceY[col] = wyTop;
                                }
                            }
                        } else {
                            int waterLayers = seaLevel - wyBase;
                            fillUniformCell(mat, xBase, ryBase, zBase, cellXz, waterLayers, (byte) FlatSurfacePalette.MAT_WATER);
                            fillUniformCell(mat, xBase, ryBase + waterLayers, zBase, cellXz, cellY - waterLayers, (byte) FlatSurfacePalette.MAT_AIR);
                            for (int dz = 0; dz < cellXz; dz++) {
                                int row = (zBase + dz) << 4;
                                for (int dx = 0; dx < cellXz; dx++) {
                                    int col = row | (xBase + dx);
                                    if (seaLevel > surfaceY[col]) surfaceY[col] = seaLevel;
                                }
                            }
                        }
                        continue;
                    }

                    trilinearFillCell(
                        mat, surfaceY, solidTopY,
                        xBase, ryBase, zBase, wyBase, cellXz, cellY, invXz, invY, seaLevel,
                        c000, c100, c010, c110, c001, c101, c011, c111
                    );
                }
            }
        }
    }

    static void trilinearFillCell(
        byte[] mat, int[] surfaceY, int[] solidTopY,
        int xBase, int ryBase, int zBase, int wyBase,
        int cellXz, int cellY, float invXz, float invY, int seaLevel,
        float c000, float c100, float c010, float c110,
        float c001, float c101, float c011, float c111
    ) {
        float d00y = (c010 - c000) * invY;
        float d10y = (c110 - c100) * invY;
        float d01y = (c011 - c001) * invY;
        float d11y = (c111 - c101) * invY;
        for (int dy = 0; dy < cellY; dy++) {
            float y00 = c000 + dy * d00y;
            float y10 = c100 + dy * d10y;
            float y01 = c001 + dy * d01y;
            float y11 = c101 + dy * d11y;
            float dz0 = (y01 - y00) * invXz;
            float dz1 = (y11 - y10) * invXz;
            int wy = wyBase + dy;
            int yOff = (ryBase + dy) << 8;
            byte negMat = wy < seaLevel ? (byte) FlatSurfacePalette.MAT_WATER : (byte) FlatSurfacePalette.MAT_AIR;
            boolean belowSea = wy < seaLevel;
            for (int dz = 0; dz < cellXz; dz++) {
                float x0 = y00 + dz * dz0;
                float x1 = y10 + dz * dz1;
                float dxStep = (x1 - x0) * invXz;
                int zRow = (zBase + dz) << 4;
                int yzOff = yOff | zRow;
                for (int dx = 0; dx < cellXz; dx++) {
                    float val = x0 + dx * dxStep;
                    int lx = xBase + dx;
                    if (val > 0.0F) {
                        mat[yzOff | lx] = FlatSurfacePalette.MAT_STONE;
                        int col = zRow | lx;
                        if (wy > solidTopY[col]) solidTopY[col] = wy;
                        if (wy + 1 > surfaceY[col]) surfaceY[col] = wy + 1;
                    } else {
                        mat[yzOff | lx] = negMat;
                        if (belowSea) {
                            int col = zRow | lx;
                            if (wy + 1 > surfaceY[col]) surfaceY[col] = wy + 1;
                        }
                    }
                }
            }
        }
    }

    private static void fillUniformCell(byte[] mat, int xBase, int ryBase, int zBase, int cellXz, int layers, byte val) {
        for (int dy = 0; dy < layers; dy++) {
            int yOff = (ryBase + dy) << 8;
            for (int dz = 0; dz < cellXz; dz++) {
                int yzOff = yOff | ((zBase + dz) << 4) | xBase;
                for (int dx = 0; dx < cellXz; dx++) mat[yzOff + dx] = val;
            }
        }
    }
}
