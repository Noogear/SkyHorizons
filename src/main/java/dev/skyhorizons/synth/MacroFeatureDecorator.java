package dev.skyhorizons.synth;

import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Semantic {@link Feature} type-whitelisted macro surface decorator (renamed from {@code SurfaceFeatureDecorator}).
 * Zero reflection: delegates feature placement and step reading to {@link NmsBridge}.
 */
public final class MacroFeatureDecorator {
    // Omit redundant WORLD_SURFACE_WG / OCEAN_FLOOR_WG (identical predicates to WORLD_SURFACE / OCEAN_FLOOR;
    // IsolatedGenWorld.getHeight transparently aliases *_WG queries to their live equivalents).
    private static final Set<Heightmap.Types> DECOR_HEIGHTMAPS = EnumSet.of(
        Heightmap.Types.WORLD_SURFACE,
        Heightmap.Types.OCEAN_FLOOR,
        Heightmap.Types.MOTION_BLOCKING,
        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    );

    record IndexedFeature(int stepOrdinal, int featureIndex, PlacedFeature feature, String path)
        implements Comparable<IndexedFeature> {
        @Override
        public int compareTo(IndexedFeature o) {
            int c = Integer.compare(this.stepOrdinal, o.stepOrdinal);
            return c != 0 ? c : Integer.compare(this.featureIndex, o.featureIndex);
        }
    }

    private static final class DecorScratch {
        final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(RandomSupport.generateUniqueSeed()));
        final BlockPos.MutableBlockPos origin = new BlockPos.MutableBlockPos();
        final ArrayList<IndexedFeature> merged = new ArrayList<>(16);
    }

    private static final ScratchPool<DecorScratch> SCRATCH = ScratchPool.of(DecorScratch::new);

    private final ChunkGenerator generator;
    private final long seed;
    private final IdentityHashMap<PlacedFeature, IndexedFeature> whitelistedByInstance;
    private final Map<Biome, List<IndexedFeature>> biomeCache = new ConcurrentHashMap<>();

    public MacroFeatureDecorator(ServerLevel level, ChunkGenerator generator) {
        this.generator = generator;
        this.seed = level.getSeed();
        this.whitelistedByInstance = buildSemanticWhitelist(level, generator);
    }

    public boolean isUsable() {
        return !whitelistedByInstance.isEmpty();
    }

    /** Fast O(1)-cached pre-check to skip IsolatedGenWorld allocation on featureless biomes (oceans, deserts, etc.). */
    public boolean hasFeatures(Holder<Biome>[] uniqueBiomes, int uniqueCount) {
        if (!isUsable() || uniqueCount <= 0) return false;
        for (int i = 0; i < uniqueCount; i++) {
            if (!featuresForBiome(uniqueBiomes[i].value()).isEmpty()) return true;
        }
        return false;
    }

    private static IdentityHashMap<PlacedFeature, IndexedFeature> buildSemanticWhitelist(ServerLevel level, ChunkGenerator generator) {
        IdentityHashMap<PlacedFeature, IndexedFeature> map = new IdentityHashMap<>();
        List<FeatureSorter.StepFeatureData> steps = NmsBridge.readFeaturesPerStep(generator);
        if (steps == null || steps.isEmpty()) return map;

        Registry<PlacedFeature> registry;
        try {
            registry = level.registryAccess().lookupOrThrow(Registries.PLACED_FEATURE);
        } catch (Throwable t) {
            return map;
        }

        int localMod = GenerationStep.Decoration.LOCAL_MODIFICATIONS.ordinal();
        int surfStruct = GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal();
        int undergroundDec = GenerationStep.Decoration.UNDERGROUND_DECORATION.ordinal();
        int vegetal = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
        int topLayer = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();

        for (int stepOrd = 0; stepOrd < steps.size(); stepOrd++) {
            if (stepOrd != localMod && stepOrd != surfStruct && stepOrd != undergroundDec
                && stepOrd != vegetal && stepOrd != topLayer) {
                continue;
            }
            FeatureSorter.StepFeatureData data = steps.get(stepOrd);
            for (PlacedFeature pf : data.features()) {
                Identifier id = registry.getKey(pf);
                String path = id != null ? id.getPath().toLowerCase(Locale.ROOT) : "";
                if (NmsBridge.isMacroPlacedFeature(pf, path)) {
                    int idx = data.indexMapping().applyAsInt(pf);
                    map.put(pf, new IndexedFeature(stepOrd, idx, pf, path));
                }
            }
        }
        return map;
    }

    ChunkGenerator generator() { return generator; }

    long seed() { return seed; }

    List<IndexedFeature> featuresForBiome(Biome biome) {
        return biomeCache.computeIfAbsent(biome, b -> {
            List<HolderSet<PlacedFeature>> byStep = b.getGenerationSettings().features();
            List<IndexedFeature> found = null;
            for (HolderSet<PlacedFeature> set : byStep) {
                for (Holder<PlacedFeature> h : set) {
                    IndexedFeature idx = whitelistedByInstance.get(h.value());
                    if (idx != null) {
                        if (found == null) found = new ArrayList<>(8);
                        found.add(idx);
                    }
                }
            }
            if (found == null) return List.of();
            Collections.sort(found);
            return List.copyOf(found);
        });
    }

    public boolean decorate(
        ProtoChunk proto, WorldGenLevel singleChunkLevel,
        int cx, int cz, SynthScratch sc, int uniqueCount, boolean primeHeightmaps
    ) {
        Holder<Biome>[] uniqueBiomes = sc.uniqueBiomes;
        if (!isUsable() || uniqueCount <= 0) return false;
        DecorScratch scratch = SCRATCH.get();
        ArrayList<IndexedFeature> merged = scratch.merged;
        merged.clear();

        if (uniqueCount == 1) {
            List<IndexedFeature> list = featuresForBiome(uniqueBiomes[0].value());
            if (list.isEmpty()) return false;
            merged.addAll(list);
        } else {
            for (int i = 0; i < uniqueCount; i++) {
                List<IndexedFeature> list = featuresForBiome(uniqueBiomes[i].value());
                for (int j = 0, m = list.size(); j < m; j++) {
                    IndexedFeature item = list.get(j);
                    if (!merged.contains(item)) merged.add(item);
                }
            }
            if (merged.isEmpty()) return false;
            Collections.sort(merged);
        }

        if (primeHeightmaps) {
            Heightmap.primeHeightmaps(proto, DECOR_HEIGHTMAPS);
            Heightmap ws = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
            if (ws != null) {
                int tMin = Integer.MAX_VALUE;
                int tMax = Integer.MIN_VALUE;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        int y = ws.getFirstAvailable(x, z);
                        if (y < tMin) tMin = y;
                        if (y > tMax) tMax = y;
                    }
                }
                sc.terrainMinSurfaceY = tMin;
                sc.terrainMaxSurfaceY = tMax;
                sc.hasTerrainSurfaceBounds = true;
            }
        }

        int baseX = cx << 4, baseZ = cz << 4;
        scratch.origin.set(baseX, proto.getMinY(), baseZ);
        long decorationSeed = scratch.random.setDecorationSeed(seed, baseX, baseZ);
        for (int i = 0, n = merged.size(); i < n; i++) {
            IndexedFeature f = merged.get(i);
            scratch.random.setFeatureSeed(decorationSeed, f.featureIndex(), f.stepOrdinal());
            NmsBridge.INSTANCE.placeFeature(f.feature(), singleChunkLevel, generator, scratch.random, scratch.origin);
        }
        return primeHeightmaps;
    }
}
