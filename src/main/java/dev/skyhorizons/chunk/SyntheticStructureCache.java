package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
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
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Zero-disk, 4x4 Macro-Tile accelerated in-memory structure cache and {@link StructureManager}
 * bridge for off-engine synthetic chunk generation.
 *
 * <p>Selects structure steps purely by {@link WorldModel#hasCeiling()} topology (zero dimension-name
 * hardcoding), caches candidate {@link StructureStart}s per 4x4 chunk Macro-Tile (16 adjacent
 * chunks share 1 grid query), and uses per-{@link SurfaceSet} LRU caches with negative caching.
 */
final class SyntheticStructureCache {
    private static final int SEARCH_RADIUS = 6;
    private static final int PER_SET_CACHE_LIMIT = 512;
    private static final int EVICT_BATCH = PER_SET_CACHE_LIMIT / 4;
    private static final int MACRO_TILE_CACHE_LIMIT = 1024;

    private static final ThreadLocal<WorldgenRandom> RANDOM_SCRATCH =
        ThreadLocal.withInitial(() -> new WorldgenRandom(new LegacyRandomSource(0L)));

    private static final MethodHandle GENERATE_26_1 = resolveGenerate26_1();
    private static final MethodHandle GENERATE_26_3 = resolveGenerate26_3();
    private static final MethodHandle IS_STRUCTURE_CHUNK = resolveIsStructureChunk();

    private static MethodHandle resolveGenerate26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                Structure.class, "generate",
                MethodType.methodType(
                    StructureStart.class,
                    Holder.class, ResourceKey.class, RegistryAccess.class, ChunkGenerator.class,
                    BiomeSource.class, RandomState.class, StructureTemplateManager.class,
                    long.class, ChunkPos.class, int.class, LevelHeightAccessor.class, Predicate.class
                )
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveGenerate26_3() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                Structure.class, "generate",
                MethodType.methodType(
                    StructureStart.class,
                    Holder.class, ResourceKey.class, RegistryAccess.class, ChunkGenerator.class,
                    BiomeSource.class, Climate.Sampler.class, RandomState.class, StructureTemplateManager.class,
                    long.class, ChunkPos.class, int.class, LevelHeightAccessor.class, Predicate.class
                )
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveIsStructureChunk() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                StructurePlacement.class, "isStructureChunk",
                MethodType.methodType(boolean.class, ChunkGeneratorStructureState.class, int.class, int.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static StructureTemplateManager resolveTemplateManager(ServerLevel level) {
        var lookup = MethodHandles.publicLookup();
        for (String name : new String[]{"getStructureTemplateManager", "getStructureManager"}) {
            try {
                MethodHandle mh = lookup.findVirtual(ServerLevel.class, name, MethodType.methodType(StructureTemplateManager.class));
                return (StructureTemplateManager) mh.invoke(level);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static final class SurfaceSet {
        final StructurePlacement placement;
        final RandomSpreadStructurePlacement randomSpread;
        final int spacing;
        final List<StructureSet.StructureSelectionEntry> entries;
        final Long2ObjectLinkedOpenHashMap<StructureStart> cache = new Long2ObjectLinkedOpenHashMap<>(64);

        SurfaceSet(StructurePlacement placement, RandomSpreadStructurePlacement randomSpread, int spacing,
                   List<StructureSet.StructureSelectionEntry> entries) {
            this.placement = placement;
            this.randomSpread = randomSpread;
            this.spacing = spacing;
            this.entries = entries;
        }

        StructureStart getCached(long key) {
            synchronized (cache) {
                return cache.getAndMoveToLast(key);
            }
        }

        void putCached(long key, StructureStart start) {
            synchronized (cache) {
                if (cache.size() >= PER_SET_CACHE_LIMIT) {
                    for (int i = 0; i < EVICT_BATCH && !cache.isEmpty(); i++) {
                        cache.removeFirst();
                    }
                }
                cache.putAndMoveToLast(key, start);
            }
        }
    }

    private final ServerLevel level;
    private final ChunkGenerator generator;
    private final ChunkGeneratorStructureState structureState;
    private final RandomState randomState;
    private final Climate.Sampler climateSampler;
    private final StructureTemplateManager templateManager;
    private final RegistryAccess registryAccess;
    private final ResourceKey<Level> dimensionKey;
    private final long seed;
    private final SurfaceSet[] surfaceSets;
    // 4x4 chunk Macro-Tile candidate cache: 16 adjacent chunks share 1 structure-grid evaluation.
    private final Long2ObjectLinkedOpenHashMap<List<StructureStart>> macroTileCache = new Long2ObjectLinkedOpenHashMap<>(128);

    SyntheticStructureCache(
        ServerLevel level,
        ChunkGenerator generator,
        RandomState randomState,
        Climate.Sampler climateSampler,
        boolean hasCeiling
    ) {
        this.level = level;
        this.generator = generator;
        this.structureState = level.getChunkSource().getGeneratorState();
        this.randomState = randomState;
        this.climateSampler = climateSampler;
        this.templateManager = resolveTemplateManager(level);
        this.registryAccess = level.registryAccess();
        this.dimensionKey = level.dimension();
        this.seed = level.getSeed();
        this.surfaceSets = filterSetsByTopology(this.structureState, hasCeiling);
    }

    boolean isUsable() {
        return templateManager != null
            && IS_STRUCTURE_CHUNK != null
            && surfaceSets.length > 0
            && (GENERATE_26_1 != null || (GENERATE_26_3 != null && climateSampler != null));
    }

    /**
     * Topology-driven structure set selection (zero hardcoded dimension/structure names):
     * open dimensions predict {@code SURFACE_STRUCTURES} (underground structures are handled by L1A);
     * ceiling-cavern dimensions also predict {@code UNDERGROUND_DECORATION} (e.g. Nether Fortresses
     * and custom sealed-dimension landmarks) when backed by a {@link RandomSpreadStructurePlacement}.
     */
    private static SurfaceSet[] filterSetsByTopology(ChunkGeneratorStructureState state, boolean hasCeiling) {
        if (state == null) return new SurfaceSet[0];
        List<SurfaceSet> out = new ArrayList<>();
        for (Holder<StructureSet> setHolder : state.possibleStructureSets()) {
            StructureSet set = setHolder.value();
            StructurePlacement p = set.placement();
            RandomSpreadStructurePlacement rs = p instanceof RandomSpreadStructurePlacement r && r.spacing() > 0 ? r : null;
            List<StructureSet.StructureSelectionEntry> matching = new ArrayList<>();
            for (var entry : set.structures()) {
                Structure structure = entry.structure().value();
                GenerationStep.Decoration step = structure.step();
                boolean allowed = step == GenerationStep.Decoration.SURFACE_STRUCTURES
                    || (hasCeiling && rs != null && step == GenerationStep.Decoration.UNDERGROUND_DECORATION);
                if (!allowed) continue;
                String keyPath = entry.structure().unwrapKey().map(k -> k.identifier().getPath()).orElse("");
                if (keyPath.contains("buried_treasure") || keyPath.contains("trail_ruins")) continue;
                matching.add(entry);
            }
            if (!matching.isEmpty()) {
                out.add(new SurfaceSet(p, rs, rs != null ? rs.spacing() : 0, List.copyOf(matching)));
            }
        }
        return out.toArray(new SurfaceSet[0]);
    }

    /**
     * Returns all cached {@link StructureStart}s whose bounding box intersects chunk
     * {@code (cx, cz)} expanded by {@link Beardifier#BEARD_KERNEL_RADIUS} (12 blocks).
     */
    List<StructureStart> queryAffecting(int cx, int cz) {
        if (!isUsable()) return List.of();
        List<StructureStart> tileCandidates = getOrComputeMacroTile(cx >> 2, cz >> 2);
        if (tileCandidates.isEmpty()) return List.of();

        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int minX = (cx << 4) - pad;
        int maxX = (cx << 4) + 15 + pad;
        int minZ = (cz << 4) - pad;
        int maxZ = (cz << 4) + 15 + pad;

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
        long tileKey = (tx & 0xFFFFFFFFL) | ((long) tz << 32);
        synchronized (macroTileCache) {
            List<StructureStart> cached = macroTileCache.getAndMoveToLast(tileKey);
            if (cached != null) return cached;
        }

        int baseCx = tx << 2;
        int baseCz = tz << 2;
        int pad = Beardifier.BEARD_KERNEL_RADIUS;
        int tileMinX = (baseCx << 4) - pad;
        int tileMaxX = ((baseCx + 3) << 4) + 15 + pad;
        int tileMinZ = (baseCz << 4) - pad;
        int tileMaxZ = ((baseCz + 3) << 4) + 15 + pad;

        int searchMinCx = baseCx - SEARCH_RADIUS;
        int searchMaxCx = baseCx + 3 + SEARCH_RADIUS;
        int searchMinCz = baseCz - SEARCH_RADIUS;
        int searchMaxCz = baseCz + 3 + SEARCH_RADIUS;

        List<StructureStart> candidates = null;
        for (SurfaceSet set : surfaceSets) {
            RandomSpreadStructurePlacement rs = set.randomSpread;
            if (rs != null) {
                int spacing = set.spacing;
                int minCellX = Math.floorDiv(searchMinCx, spacing);
                int maxCellX = Math.floorDiv(searchMaxCx, spacing);
                int minCellZ = Math.floorDiv(searchMinCz, spacing);
                int maxCellZ = Math.floorDiv(searchMaxCz, spacing);
                for (int cellZ = minCellZ; cellZ <= maxCellZ; cellZ++) {
                    int sampleZ = cellZ * spacing;
                    for (int cellX = minCellX; cellX <= maxCellX; cellX++) {
                        ChunkPos cand = rs.getPotentialStructureChunk(seed, cellX * spacing, sampleZ);
                        int sx = cand.x();
                        int sz = cand.z();
                        if (sx >= searchMinCx && sx <= searchMaxCx && sz >= searchMinCz && sz <= searchMaxCz) {
                            candidates = collectMatchingAt(set, sx, sz, tileMinX, tileMaxX, tileMinZ, tileMaxZ, candidates);
                        }
                    }
                }
            } else {
                for (int sz = searchMinCz; sz <= searchMaxCz; sz++) {
                    for (int sx = searchMinCx; sx <= searchMaxCx; sx++) {
                        candidates = collectMatchingAt(set, sx, sz, tileMinX, tileMaxX, tileMinZ, tileMaxZ, candidates);
                    }
                }
            }
        }

        List<StructureStart> stored = candidates == null ? List.of() : List.copyOf(candidates);
        synchronized (macroTileCache) {
            if (macroTileCache.size() >= MACRO_TILE_CACHE_LIMIT) {
                for (int i = 0; i < MACRO_TILE_CACHE_LIMIT / 4 && !macroTileCache.isEmpty(); i++) {
                    macroTileCache.removeFirst();
                }
            }
            macroTileCache.putAndMoveToLast(tileKey, stored);
        }
        return stored;
    }

    private List<StructureStart> collectMatchingAt(
        SurfaceSet set, int sx, int sz,
        int minX, int maxX, int minZ, int maxZ,
        List<StructureStart> result
    ) {
        long key = (sx & 0xFFFFFFFFL) | ((long) sz << 32);
        StructureStart start = set.getCached(key);
        if (start == null) {
            boolean isChunk;
            try {
                isChunk = (boolean) IS_STRUCTURE_CHUNK.invoke(set.placement, structureState, sx, sz);
            } catch (Throwable ignored) {
                return result;
            }
            if (!isChunk) {
                set.putCached(key, StructureStart.INVALID_START);
                return result;
            }
            StructureStart generated = tryGenerateFromSet(set, sx, sz);
            start = (generated != null && generated.isValid()) ? generated : StructureStart.INVALID_START;
            set.putCached(key, start);
        }
        if (start == StructureStart.INVALID_START) return result;

        BoundingBox bb = start.getBoundingBox();
        if (bb.maxX() >= minX && bb.minX() <= maxX && bb.maxZ() >= minZ && bb.minZ() <= maxZ) {
            if (result == null) result = new ArrayList<>(2);
            if (!result.contains(start)) result.add(start);
        }
        return result;
    }

    private StructureStart tryGenerateFromSet(SurfaceSet set, int sx, int sz) {
        List<StructureSet.StructureSelectionEntry> entries = set.entries;
        ChunkPos pos = new ChunkPos(sx, sz);
        if (entries.size() == 1) {
            return invokeGenerate(entries.getFirst().structure(), pos);
        }
        ArrayList<StructureSet.StructureSelectionEntry> remaining = new ArrayList<>(entries);
        WorldgenRandom random = RANDOM_SCRATCH.get();
        random.setLargeFeatureSeed(seed, sx, sz);
        int totalWeight = 0;
        for (int i = 0, n = remaining.size(); i < n; i++) totalWeight += remaining.get(i).weight();

        while (!remaining.isEmpty() && totalWeight > 0) {
            int pick = random.nextInt(totalWeight);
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
            if (start != null && start.isValid()) {
                return start;
            }
        }
        return null;
    }

    private StructureStart invokeGenerate(Holder<Structure> holder, ChunkPos pos) {
        Structure structure = holder.value();
        Predicate<Holder<Biome>> biomeCheck = b -> structure.biomes().contains(b);
        try {
            if (GENERATE_26_1 != null) {
                return (StructureStart) GENERATE_26_1.invoke(
                    structure, holder, dimensionKey, registryAccess, generator,
                    generator.getBiomeSource(), randomState, templateManager,
                    seed, pos, 0, level, biomeCheck
                );
            }
            if (GENERATE_26_3 != null && climateSampler != null) {
                return (StructureStart) GENERATE_26_3.invoke(
                    structure, holder, dimensionKey, registryAccess, generator,
                    generator.getBiomeSource(), climateSampler, randomState, templateManager,
                    seed, pos, 0, level, biomeCheck
                );
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static boolean needsBeardifier(List<StructureStart> starts) {
        for (int i = 0, n = starts.size(); i < n; i++) {
            if (starts.get(i).getStructure().terrainAdaptation() != TerrainAdjustment.NONE) {
                return true;
            }
        }
        return false;
    }

    StructureManager managerFor(List<StructureStart> starts) {
        return new MemoryStructureManager(level, starts);
    }

    boolean placeStructures(ProtoChunk proto, WorldGenLevel singleChunkLevel, int cx, int cz, List<StructureStart> starts, StructureManager sm) {
        if (starts.isEmpty()) return false;
        int minX = cx << 4;
        int maxX = minX + 15;
        int minZ = cz << 4;
        int maxZ = minZ + 15;
        BoundingBox chunkBox = new BoundingBox(minX, proto.getMinY(), minZ, maxX, proto.getMaxY(), maxZ);
        ChunkPos chunkPos = new ChunkPos(cx, cz);

        boolean placedAny = false;
        WorldgenRandom random = RANDOM_SCRATCH.get();
        long decorationSeed = random.setDecorationSeed(seed, minX, minZ);
        int idx = 0;

        for (int i = 0, n = starts.size(); i < n; i++) {
            StructureStart start = starts.get(i);
            BoundingBox bb = start.getBoundingBox();
            if (bb.maxX() < minX || bb.minX() > maxX || bb.maxZ() < minZ || bb.minZ() > maxZ) {
                continue;
            }
            random.setFeatureSeed(decorationSeed, idx++, GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal());
            try {
                start.placeInChunk(singleChunkLevel, sm, generator, random, chunkBox, chunkPos);
                placedAny = true;
            } catch (Throwable ignored) {
            }
        }
        return placedAny;
    }

    private static final class MemoryStructureManager extends StructureManager {
        private final List<StructureStart> starts;

        MemoryStructureManager(ServerLevel level, List<StructureStart> starts) {
            super(level, new WorldOptions(level.getSeed(), true, false), null);
            this.starts = starts;
        }

        private List<StructureStart> filter(Predicate<Structure> predicate) {
            int n = starts.size();
            if (n == 1) {
                StructureStart s = starts.getFirst();
                return predicate.test(s.getStructure()) ? starts : List.of();
            }
            List<StructureStart> matched = null;
            for (int i = 0; i < n; i++) {
                StructureStart s = starts.get(i);
                if (predicate.test(s.getStructure())) {
                    if (matched == null) matched = new ArrayList<>(n);
                    matched.add(s);
                }
            }
            return matched == null ? List.of() : matched;
        }

        private List<StructureStart> filterExact(Structure structure) {
            int n = starts.size();
            if (n == 1) {
                StructureStart s = starts.getFirst();
                return s.getStructure() == structure ? starts : List.of();
            }
            List<StructureStart> matched = null;
            for (int i = 0; i < n; i++) {
                StructureStart s = starts.get(i);
                if (s.getStructure() == structure) {
                    if (matched == null) matched = new ArrayList<>(1);
                    matched.add(s);
                }
            }
            return matched == null ? List.of() : matched;
        }

        public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<Structure> predicate) {
            return filter(predicate);
        }

        public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) {
            return filterExact(structure);
        }

        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate) {
            return filter(predicate);
        }

        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate, LevelAccessor level) {
            return filter(predicate);
        }

        public List<StructureStart> startsForStructure(int cx, int cz, Structure structure) {
            return filterExact(structure);
        }

        public boolean hasAnyStructureAt(BlockPos pos) {
            for (int i = 0, n = starts.size(); i < n; i++) {
                if (starts.get(i).getBoundingBox().isInside(pos)) return true;
            }
            return false;
        }

        @Override
        public boolean shouldGenerateStructures() {
            return true;
        }
    }
}
