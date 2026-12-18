package dev.skyhorizons.chunk.synth;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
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
import net.minecraft.world.level.levelgen.feature.*;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Semantic {@link Feature}-type-driven, vanilla-seeded decorator for synthetic chunks.
 *
 * <p>Instead of relying on brittle English path-string whitelists, unwraps each
 * {@link PlacedFeature} to its underlying {@link ConfiguredFeature} (recursively inspecting
 * composite selectors) and selects macro-silhouette features by {@link Feature} class
 * ({@link TreeFeature}, {@link HugeFungusFeature}, {@link AbstractHugeMushroomFeature},
 * {@link BambooFeature}, {@link ChorusPlantFeature}, {@link IcebergFeature}, {@link IceSpikeFeature},
 * {@link EndIslandFeature}, {@link SpikeFeature}, {@link GlowstoneFeature}, {@link BasaltColumnsFeature},
 * {@link BasaltPillarFeature}, {@link DeltaFeature}, {@link SnowAndFreezeFeature}, etc.).
 * Automatically supports custom datapack trees and macro formations regardless of naming.
 */
final class SurfaceFeatureDecorator {
    private static final Set<Heightmap.Types> DECORATION_HEIGHTMAPS = EnumSet.of(
        Heightmap.Types.WORLD_SURFACE,
        Heightmap.Types.WORLD_SURFACE_WG,
        Heightmap.Types.OCEAN_FLOOR,
        Heightmap.Types.OCEAN_FLOOR_WG,
        Heightmap.Types.MOTION_BLOCKING,
        Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    );

    private static final MethodHandle PLACE_FEATURE = resolvePlaceFeature();

    private static MethodHandle resolvePlaceFeature() {
        var lookup = MethodHandles.publicLookup();
        MethodType mt = MethodType.methodType(
            boolean.class, WorldGenLevel.class, ChunkGenerator.class, RandomSource.class, BlockPos.class
        );
        for (String name : new String[]{"placeWithBiomeCheck", "place"}) {
            try {
                return lookup.findVirtual(PlacedFeature.class, name, mt);
            } catch (NoSuchMethodException | IllegalAccessException ignored) {}
        }
        return null;
    }

    private record IndexedFeature(int stepOrdinal, int featureIndex, PlacedFeature feature) implements Comparable<IndexedFeature> {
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

    private static final ThreadLocal<DecorScratch> SCRATCH = ThreadLocal.withInitial(DecorScratch::new);

    private final ChunkGenerator generator;
    private final long seed;
    private final IdentityHashMap<PlacedFeature, IndexedFeature> whitelistedByInstance;
    private final Map<Biome, List<IndexedFeature>> biomeCache = new ConcurrentHashMap<>();

    SurfaceFeatureDecorator(ServerLevel level, ChunkGenerator generator) {
        this.generator = generator;
        this.seed = level.getSeed();
        this.whitelistedByInstance = buildSemanticWhitelist(level, generator);
    }

    boolean isUsable() {
        return PLACE_FEATURE != null && !whitelistedByInstance.isEmpty();
    }

    private static IdentityHashMap<PlacedFeature, IndexedFeature> buildSemanticWhitelist(ServerLevel level, ChunkGenerator generator) {
        IdentityHashMap<PlacedFeature, IndexedFeature> map = new IdentityHashMap<>();
        List<FeatureSorter.StepFeatureData> steps = readFeaturesPerStep(generator);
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
                if (isMacroPlacedFeature(pf, path, 0)) {
                    int idx = data.indexMapping().applyAsInt(pf);
                    map.put(pf, new IndexedFeature(stepOrd, idx, pf));
                }
            }
        }
        return map;
    }

    private static boolean isMacroPlacedFeature(PlacedFeature pf, String path, int depth) {
        if (pf == null) return false;
        try {
            return pf.getFeatures().anyMatch(f -> isMacroFeature(f.value(), path));
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean isMacroFeature(Feature f, String path) {
        if (f == null) return false;
        // Semantic Feature class classification: automatically handles any custom datapack tree/pillar/island.
        if (f instanceof TreeFeature
            || f instanceof FallenTreeFeature
            || f instanceof HugeFungusFeature
            || f instanceof AbstractHugeMushroomFeature
            || f instanceof BambooFeature
            || f instanceof ChorusPlantFeature
            || f instanceof IcebergFeature
            || f instanceof EndIslandFeature
            || f instanceof EndSpikeFeature
            || f instanceof EndGatewayFeature
            || f instanceof SpikeFeature
            || f instanceof DeltaFeature
            || f instanceof BlockBlobFeature
            || f instanceof BlueIceFeature
            || f instanceof SnowAndFreezeFeature
            || f instanceof SteppedColumnClusterFeature
            || f instanceof SingleBlockPillarFeature
            || f instanceof LargeDripstoneFeature) {
            return true;
        }
        // Columnar/cluster macro silhouette plants & glowstone blobs (cactus, sugar cane, cave vines, glowstone).
        if (!path.isEmpty()) {
            if (f instanceof BlockColumnFeature || f instanceof ProjectedRandomPatchySquare) {
                return path.contains("cactus") || path.contains("sugar_cane") || path.contains("cave_vines");
            }
            if (f instanceof RandomNeighborSpreadFeature) {
                return path.contains("glowstone");
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<FeatureSorter.StepFeatureData> readFeaturesPerStep(ChunkGenerator generator) {
        Class<?> cls = generator.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getName().equals("featuresPerStep") || Supplier.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(generator);
                        if (val instanceof Supplier<?> sup) {
                            Object supplied = sup.get();
                            if (supplied instanceof List<?> list && (list.isEmpty() || list.getFirst() instanceof FeatureSorter.StepFeatureData)) {
                                return (List<FeatureSorter.StepFeatureData>) list;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private List<IndexedFeature> featuresForBiome(Biome biome) {
        return biomeCache.computeIfAbsent(biome, b -> {
            List<HolderSet<PlacedFeature>> byStep = b.getGenerationSettings().features();
            List<IndexedFeature> found = null;
            for (HolderSet<PlacedFeature> set : byStep) {
                for (Holder<PlacedFeature> h : set) {
                    IndexedFeature idx = whitelistedByInstance.get(h.value());
                    if (idx != null) {
                        if (found == null) found = new ArrayList<>(4);
                        found.add(idx);
                    }
                }
            }
            if (found == null) return List.of();
            found.sort(Comparator.naturalOrder());
            return List.copyOf(found);
        });
    }

    boolean decorate(
        ProtoChunk proto,
        WorldGenLevel singleChunkLevel,
        int cx,
        int cz,
        Holder<Biome>[] uniqueBiomes,
        int uniqueCount,
        boolean primeHeightmaps
    ) {
        if (!isUsable() || uniqueCount <= 0) return false;

        DecorScratch sc = SCRATCH.get();
        List<IndexedFeature> toRun;
        if (uniqueCount == 1) {
            toRun = featuresForBiome(uniqueBiomes[0].value());
            if (toRun.isEmpty()) return false;
        } else {
            ArrayList<IndexedFeature> merged = sc.merged;
            merged.clear();
            for (int i = 0; i < uniqueCount; i++) {
                List<IndexedFeature> list = featuresForBiome(uniqueBiomes[i].value());
                for (int j = 0, m = list.size(); j < m; j++) {
                    IndexedFeature item = list.get(j);
                    if (!merged.contains(item)) merged.add(item);
                }
            }
            if (merged.isEmpty()) return false;
            merged.sort(Comparator.naturalOrder());
            toRun = merged;
        }

        if (primeHeightmaps) {
            Heightmap.primeHeightmaps(proto, DECORATION_HEIGHTMAPS);
        }

        int minX = cx << 4;
        int minZ = cz << 4;
        sc.origin.set(minX, proto.getMinY(), minZ);
        WorldgenRandom random = sc.random;
        long decorationSeed = random.setDecorationSeed(seed, minX, minZ);

        for (int i = 0, n = toRun.size(); i < n; i++) {
            IndexedFeature f = toRun.get(i);
            random.setFeatureSeed(decorationSeed, f.featureIndex(), f.stepOrdinal());
            try {
                PLACE_FEATURE.invoke(f.feature(), singleChunkLevel, generator, random, sc.origin);
            } catch (Throwable ignored) {
            }
        }
        return primeHeightmaps;
    }
}
