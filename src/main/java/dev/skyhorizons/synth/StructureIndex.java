package dev.skyhorizons.synth;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.core.ShardedLongCache;
import dev.skyhorizons.nms.AbstractStructureManager;
import dev.skyhorizons.nms.NmsWorldGen;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 4x4 Macro-Tile accelerated topology-aware structure index.
 * Zero reflection: delegates all 26.1/26.3 handles to {@link NmsWorldGen} and uses
 * {@link ShardedLongCache} + {@link AbstractStructureManager}.
 */
public final class StructureIndex {
    private static final int SEARCH_RADIUS = 6;
    private static final int PER_SET_CACHE_LIMIT = 512;
    private static final int MACRO_TILE_CACHE_LIMIT = 2048;

    private static final ScratchPool<WorldgenRandom> PLACE_RANDOM =
        ScratchPool.of(() -> new WorldgenRandom(new LegacyRandomSource(0L)));

    private static final class SurfaceSet {
        final StructurePlacement placement;
        final RandomSpreadStructurePlacement randomSpread;
        final int spacing;
        final List<StructureSet.StructureSelectionEntry> entries;
        final ShardedLongCache<StructureStart> cache = new ShardedLongCache<>(PER_SET_CACHE_LIMIT);

        SurfaceSet(StructurePlacement placement, RandomSpreadStructurePlacement randomSpread, int spacing,
                   List<StructureSet.StructureSelectionEntry> entries) {
            this.placement = placement;
            this.randomSpread = randomSpread;
            this.spacing = spacing;
            this.entries = entries;
        }
    }

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final ChunkGeneratorStructureState structureState;
    private final BiomeSource biomeSource;
    private final Climate.Sampler climateSampler;
    private final RandomState randomState;
    private final RegistryAccess registries;
    private final ResourceKey<net.minecraft.world.level.Level> dimension;
    private final StructureTemplateManager templateManager;
    private final LevelHeightAccessor heightAccessor;
    private final long seed;
    private final SurfaceSet[] surfaceSets;
    private final ShardedLongCache<List<StructureStart>> macroTileCache = new ShardedLongCache<>(MACRO_TILE_CACHE_LIMIT);

    public StructureIndex(
        ServerLevel level, ChunkGenerator generator, RandomState randomState,
        Climate.Sampler climateSampler, boolean hasCeiling
    ) {
        this.level = level;
        this.generator = generator;
        this.structureState = level.getChunkSource().getGeneratorState();
        this.biomeSource = generator.getBiomeSource();
        this.climateSampler = climateSampler;
        this.randomState = randomState;
        this.registries = level.registryAccess();
        this.dimension = level.dimension();
        this.templateManager = NmsWorldGen.resolveTemplateManager(level);
        this.heightAccessor = level;
        this.seed = level.getSeed();
        this.surfaceSets = filterSetsByTopology(this.structureState, hasCeiling);
    }

    public boolean isUsable() {
        return (NmsWorldGen.HAS_STRUCTURE_GEN_26_1 || (NmsWorldGen.HAS_STRUCTURE_GEN_26_3 && climateSampler != null))
            && templateManager != null && surfaceSets.length > 0;
    }

    private static SurfaceSet[] filterSetsByTopology(ChunkGeneratorStructureState state, boolean hasCeiling) {
        if (state == null) return new SurfaceSet[0];
        List<SurfaceSet> result = new ArrayList<>();
        for (Holder<StructureSet> holder : state.possibleStructureSets()) {
            StructureSet set = holder.value();
            StructurePlacement placement = set.placement();
            RandomSpreadStructurePlacement rs = placement instanceof RandomSpreadStructurePlacement r && r.spacing() > 0 ? r : null;
            List<StructureSet.StructureSelectionEntry> matching = new ArrayList<>();
            for (var entry : set.structures()) {
                GenerationStep.Decoration step = entry.structure().value().step();
                boolean keep = step == GenerationStep.Decoration.SURFACE_STRUCTURES
                    || (hasCeiling && rs != null && step == GenerationStep.Decoration.UNDERGROUND_DECORATION);
                if (!keep) continue;
                String keyPath = entry.structure().unwrapKey().map(k -> k.identifier().getPath()).orElse("");
                if (keyPath.contains("buried_treasure") || keyPath.contains("trail_ruins")) continue;
                matching.add(entry);
            }
            if (matching.isEmpty()) continue;
            int spacing = rs != null ? rs.spacing() : 0;
            result.add(new SurfaceSet(placement, rs, spacing, List.copyOf(matching)));
        }
        return result.toArray(SurfaceSet[]::new);
    }

    public boolean isCachedEmpty(int cx, int cz) {
        if (!isUsable()) return true;
        List<StructureStart> tileCandidates = macroTileCache.peek(ChunkKeys.macroTileKey(cx, cz));
        if (tileCandidates == null) return false;
        if (tileCandidates.isEmpty()) return true;
        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int minX = (cx << 4) - pad, maxX = (cx << 4) + 15 + pad;
        int minZ = (cz << 4) - pad, maxZ = (cz << 4) + 15 + pad;
        for (int i = 0, n = tileCandidates.size(); i < n; i++) {
            BoundingBox bb = tileCandidates.get(i).getBoundingBox();
            if (bb.maxX() >= minX && bb.minX() <= maxX && bb.maxZ() >= minZ && bb.minZ() <= maxZ) return false;
        }
        return true;
    }

    public List<StructureStart> queryAffecting(int cx, int cz) {
        if (!isUsable()) return List.of();
        List<StructureStart> tileCandidates = getOrComputeMacroTile(cx >> 2, cz >> 2);
        if (tileCandidates.isEmpty()) return List.of();

        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int minX = (cx << 4) - pad, maxX = (cx << 4) + 15 + pad;
        int minZ = (cz << 4) - pad, maxZ = (cz << 4) + 15 + pad;
        List<StructureStart> result = null;
        for (int i = 0, n = tileCandidates.size(); i < n; i++) {
            StructureStart start = tileCandidates.get(i);
            BoundingBox bb = start.getBoundingBox();
            if (bb.maxX() >= minX && bb.minX() <= maxX && bb.maxZ() >= minZ && bb.minZ() <= maxZ) {
                if (result == null) result = new ArrayList<>(2);
                result.add(start);
            }
        }
        return result == null ? List.of() : result;
    }

    private List<StructureStart> getOrComputeMacroTile(int tx, int tz) {
        long tileKey = ChunkKeys.pack(tx, tz);
        return macroTileCache.getOrCompute(tileKey, k -> {
            int baseCx = tx << 2;
            int baseCz = tz << 2;
            int pad = Beardifier.BEARD_KERNEL_RADIUS;
            int minBlockX = (baseCx << 4) - pad, maxBlockX = ((baseCx + 3) << 4) + 15 + pad;
            int minBlockZ = (baseCz << 4) - pad, maxBlockZ = ((baseCz + 3) << 4) + 15 + pad;
            int searchMinCx = baseCx - SEARCH_RADIUS, searchMaxCx = baseCx + 3 + SEARCH_RADIUS;
            int searchMinCz = baseCz - SEARCH_RADIUS, searchMaxCz = baseCz + 3 + SEARCH_RADIUS;

            List<StructureStart> result = null;
            for (SurfaceSet set : surfaceSets) {
                if (set.randomSpread != null && set.spacing > 0) {
                    int spacing = set.spacing;
                    int minCellX = Math.floorDiv(searchMinCx, spacing);
                    int maxCellX = Math.floorDiv(searchMaxCx, spacing);
                    int minCellZ = Math.floorDiv(searchMinCz, spacing);
                    int maxCellZ = Math.floorDiv(searchMaxCz, spacing);
                    long structSeed = structureState.getLevelSeed();
                    for (int gx = minCellX; gx <= maxCellX; gx++) {
                        for (int gz = minCellZ; gz <= maxCellZ; gz++) {
                            ChunkPos cand = set.randomSpread.getPotentialStructureChunk(structSeed, gx * spacing, gz * spacing);
                            int sx = cand.x(), sz = cand.z();
                            if (sx < searchMinCx || sx > searchMaxCx || sz < searchMinCz || sz > searchMaxCz) continue;
                            result = collectMatchingAt(set, sx, sz, minBlockX, maxBlockX, minBlockZ, maxBlockZ, result);
                        }
                    }
                } else {
                    for (int sx = searchMinCx; sx <= searchMaxCx; sx++) {
                        for (int sz = searchMinCz; sz <= searchMaxCz; sz++) {
                            result = collectMatchingAt(set, sx, sz, minBlockX, maxBlockX, minBlockZ, maxBlockZ, result);
                        }
                    }
                }
            }
            return result == null ? List.of() : List.copyOf(result);
        });
    }

    private List<StructureStart> collectMatchingAt(
        SurfaceSet set, int sx, int sz,
        int minX, int maxX, int minZ, int maxZ,
        List<StructureStart> result
    ) {
        long key = ChunkKeys.pack(sx, sz);
        StructureStart start = set.cache.get(key);
        if (start == null) {
            start = tryGenerateFromSet(set, sx, sz);
            set.cache.put(key, start);
        }
        if (start != StructureStart.INVALID_START && start.isValid()) {
            BoundingBox bb = start.getBoundingBox();
            if (bb.maxX() >= minX && bb.minX() <= maxX && bb.maxZ() >= minZ && bb.minZ() <= maxZ) {
                if (result == null) result = new ArrayList<>(4);
                if (!result.contains(start)) result.add(start);
            }
        }
        return result;
    }

    private StructureStart tryGenerateFromSet(SurfaceSet set, int sx, int sz) {
        if (!NmsWorldGen.isStructureChunk(set.placement, structureState, sx, sz)) {
            return StructureStart.INVALID_START;
        }
        ChunkPos pos = new ChunkPos(sx, sz);
        if (set.entries.size() == 1) {
            return invokeGenerate(set.entries.getFirst().structure(), pos);
        }
        List<StructureSet.StructureSelectionEntry> remaining = new ArrayList<>(set.entries);
        int totalWeight = 0;
        for (int i = 0, n = remaining.size(); i < n; i++) totalWeight += remaining.get(i).weight();
        if (totalWeight <= 0) return StructureStart.INVALID_START;
        WorldgenRandom rand = PLACE_RANDOM.get();
        rand.setLargeFeatureSeed(seed, sx, sz);
        while (!remaining.isEmpty() && totalWeight > 0) {
            int pick = rand.nextInt(totalWeight);
            int idx = 0;
            for (int i = 0, n = remaining.size(); i < n; i++) {
                pick -= remaining.get(i).weight();
                if (pick < 0) {
                    idx = i;
                    break;
                }
            }
            var chosen = remaining.remove(idx);
            totalWeight -= chosen.weight();
            StructureStart start = invokeGenerate(chosen.structure(), pos);
            if (start != StructureStart.INVALID_START && start.isValid()) {
                return start;
            }
        }
        return StructureStart.INVALID_START;
    }

    private StructureStart invokeGenerate(Holder<Structure> holder, ChunkPos pos) {
        Predicate<Holder<Biome>> biomePred = b -> holder.value().biomes().contains(b);
        StructureStart start = NmsWorldGen.generateStructure(
            holder, dimension, registries, generator, biomeSource, climateSampler,
            randomState, templateManager, seed, pos, heightAccessor, biomePred);
        return (start != null && start.isValid()) ? start : StructureStart.INVALID_START;
    }

    public static boolean needsBeardifier(List<StructureStart> starts) {
        for (int i = 0, n = starts.size(); i < n; i++) {
            if (starts.get(i).getStructure().terrainAdaptation() != TerrainAdjustment.NONE) return true;
        }
        return false;
    }

    public StructureManager managerFor(List<StructureStart> starts) {
        return AbstractStructureManager.of(level, starts);
    }

    public boolean placeStructures(
        ProtoChunk proto, WorldGenLevel singleChunkLevel,
        int cx, int cz, List<StructureStart> starts, StructureManager sm
    ) {
        if (starts.isEmpty()) return false;
        int minX = cx << 4, maxX = minX + 15;
        int minZ = cz << 4, maxZ = minZ + 15;
        BoundingBox chunkBox = new BoundingBox(minX, proto.getMinY(), minZ,
            maxX, proto.getMinY() + proto.getHeight() - 1, maxZ);
        ChunkPos chunkPos = new ChunkPos(cx, cz);
        WorldgenRandom rand = PLACE_RANDOM.get();
        long decorationSeed = rand.setDecorationSeed(seed, minX, minZ);
        int idx = 0;
        boolean placedAny = false;
        for (int i = 0, n = starts.size(); i < n; i++) {
            StructureStart start = starts.get(i);
            if (!start.isValid()) continue;
            BoundingBox bb = start.getBoundingBox();
            if (bb.maxX() < minX || bb.minX() > maxX || bb.maxZ() < minZ || bb.minZ() > maxZ) continue;
            rand.setFeatureSeed(decorationSeed, idx++, start.getStructure().step().ordinal());
            try {
                start.placeInChunk(singleChunkLevel, sm, generator, rand, chunkBox, chunkPos);
                placedAny = true;
            } catch (Error e) { throw e; } catch (Throwable ignored) {}
        }
        return placedAny;
    }
}
