package dev.skyhorizons.chunk.synth;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.bukkit.craftbukkit.generator.CustomChunkGenerator;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;

/**
 * Cross-version NMS adapter for MC 26.1.x and MC 26.3+ noise terrain, biome sampling,
 * preliminary surface height estimation, and no-op structure manager isolation.
 *
 * <p>All {@link MethodHandle}s are {@code static final} so the JIT inlines invocation sites
 * directly with zero reflective dispatch overhead on the synthetic hot path.
 */
final class SynthNmsAdapter {
    private static final MethodHandle NOISE_FILL_26_1 = resolveFillFromNoise26_1();
    private static final MethodHandle NOISE_SURFACE_26_1 = resolveBuildSurface26_1();
    private static final MethodHandle NOISE_TERRAIN_26_3 = resolveBuildTerrain26_3();
    private static final MethodHandle CLIMATE_SAMPLER_26_1 = resolveClimateSampler26_1();
    private static final MethodHandle CLIMATE_SAMPLER_26_3 = resolveClimateSampler26_3();
    private static final Object EMPTY_SAMPLER_CONTEXT = resolveEmptySamplerContext();
    private static final MethodHandle BIOME_GET_26_1 = resolveBiomeGet26_1();
    private static final MethodHandle BIOME_RESOLVER_26_3 = resolveBiomeResolver26_3();
    private static final MethodHandle BIOME_MANAGER_WITH_SOURCE = resolveBiomeManagerWithSource();

    static final boolean HAS_NOISE_3D_26_1 = NOISE_FILL_26_1 != null && NOISE_SURFACE_26_1 != null;
    static final boolean HAS_NOISE_3D_26_3 = NOISE_TERRAIN_26_3 != null;
    static final boolean HAS_NOISE_3D = HAS_NOISE_3D_26_1 || HAS_NOISE_3D_26_3;

    private SynthNmsAdapter() {}

    @FunctionalInterface
    interface QuartBiomeLookup {
        Holder<Biome> getNoiseBiome(int qx, int qy, int qz);
    }

    /**
     * Blocks all {@link StructureManager} lookups across MC 26.1.x and MC 26.3+ so
     * {@code Beardifier} returns {@code EMPTY} immediately when no structures need terrain blending.
     */
    static final class NoOpStructureManager extends StructureManager {
        NoOpStructureManager(ServerLevel level) {
            super(level, new WorldOptions(level.getSeed(), false, false), null);
        }

        public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<Structure> predicate) { return List.of(); }
        public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) { return List.of(); }
        public boolean hasAnyStructureAt(BlockPos pos) { return false; }
        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate) { return List.of(); }
        public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate, LevelAccessor level) { return List.of(); }
        public List<StructureStart> startsForStructure(int cx, int cz, Structure structure) { return List.of(); }

        @Override
        public boolean shouldGenerateStructures() {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    static boolean runNoiseAndSurface(
        NoiseBasedChunkGenerator noiseGenerator,
        WorldGenerationContext genContext,
        RandomState randomState,
        BiomeManager baseBiomeManager,
        Registry<Biome> biomeRegistry,
        ProtoChunk proto,
        StructureManager sm,
        int cx,
        int cz
    ) {
        try {
            if (HAS_NOISE_3D_26_1) {
                ((CompletableFuture<ChunkAccess>) NOISE_FILL_26_1.invoke(
                    noiseGenerator, Blender.empty(), randomState, sm, proto)).join();
                BiomeManager chunkBiomes = biomeManagerForChunk(baseBiomeManager, proto);
                NOISE_SURFACE_26_1.invoke(
                    noiseGenerator, proto, genContext, randomState, sm, chunkBiomes, biomeRegistry, Blender.empty());
                return true;
            }
            if (HAS_NOISE_3D_26_3) {
                BiomeManager chunkBiomes = biomeManagerForChunk(baseBiomeManager, proto);
                ((CompletableFuture<ChunkAccess>) NOISE_TERRAIN_26_3.invoke(
                    noiseGenerator, proto, Blender.empty(), randomState, sm, chunkBiomes, null, new HashSet<Holder<Biome>>())).join();
                return true;
            }
            return false;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Noise surface synthesis failed for " + cx + "," + cz, t);
        }
    }

    static ChunkGenerator unwrapGenerator(ChunkGenerator gen) {
        int depth = 0;
        while (gen instanceof CustomChunkGenerator custom && depth++ < 4) {
            ChunkGenerator delegate = custom.getDelegate();
            if (delegate == null || delegate == gen) break;
            gen = delegate;
        }
        return gen;
    }

    static Climate.Sampler resolveSampler(RandomState randomState) {
        try {
            if (CLIMATE_SAMPLER_26_1 != null) {
                return (Climate.Sampler) CLIMATE_SAMPLER_26_1.invoke(randomState);
            }
            if (CLIMATE_SAMPLER_26_3 != null && EMPTY_SAMPLER_CONTEXT != null) {
                return (Climate.Sampler) CLIMATE_SAMPLER_26_3.invoke(randomState, EMPTY_SAMPLER_CONTEXT);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    static QuartBiomeLookup resolveNoiseBiomeSource(
        BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler
    ) {
        if (BIOME_GET_26_1 != null && sampler != null) {
            return (qx, qy, qz) -> {
                try {
                    return (Holder<Biome>) BIOME_GET_26_1.invoke(biomeSource, qx, qy, qz, sampler);
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable t) {
                    throw new IllegalStateException(t);
                }
            };
        }
        if (BIOME_RESOLVER_26_3 != null) {
            try {
                Object resolver = BIOME_RESOLVER_26_3.invoke(biomeSource, randomState);
                MethodHandle getMethod = MethodHandles.publicLookup().findVirtual(
                    resolver.getClass(), "getNoiseBiome",
                    MethodType.methodType(Holder.class, int.class, int.class, int.class)
                ).bindTo(resolver);
                return (qx, qy, qz) -> {
                    try {
                        return (Holder<Biome>) getMethod.invoke(qx, qy, qz);
                    } catch (RuntimeException | Error e) {
                        throw e;
                    } catch (Throwable t) {
                        throw new IllegalStateException(t);
                    }
                };
            } catch (Throwable ignored) {}
        }
        return null;
    }

    static BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk) {
        if (BIOME_MANAGER_WITH_SOURCE == null) return base;
        try {
            return (BiomeManager) BIOME_MANAGER_WITH_SOURCE.invokeExact(base, chunk);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            return base;
        }
    }

    static IntBinaryOperator resolveSurfaceEstimator(RandomState randomState) {
        if (randomState == null) return null;
        var lookup = MethodHandles.publicLookup();
        // MC 26.1.x: randomState.router().preliminarySurfaceLevel().compute(new SinglePointContext(x, 0, z))
        try {
            MethodHandle routerMh = lookup.findVirtual(RandomState.class, "router",
                MethodType.methodType(Class.forName("net.minecraft.world.level.levelgen.NoiseRouter")));
            Object router = routerMh.invoke(randomState);
            Class<?> dfClass = Class.forName("net.minecraft.world.level.levelgen.DensityFunction");
            MethodHandle prelimMh = lookup.findVirtual(router.getClass(), "preliminarySurfaceLevel", MethodType.methodType(dfClass));
            Object prelimFn = prelimMh.invoke(router);
            Class<?> ctxIface = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$FunctionContext");
            Class<?> singleCtx = Class.forName("net.minecraft.world.level.levelgen.DensityFunction$SinglePointContext");
            MethodHandle ctxCtor = lookup.findConstructor(singleCtx, MethodType.methodType(void.class, int.class, int.class, int.class));
            MethodHandle computeMh = lookup.findVirtual(dfClass, "compute", MethodType.methodType(double.class, ctxIface)).bindTo(prelimFn);
            return (bx, bz) -> {
                try {
                    Object ctx = ctxCtor.invoke(bx, 0, bz);
                    return (int) Math.floor((double) computeMh.invoke(ctx));
                } catch (Throwable t) {
                    return Integer.MIN_VALUE;
                }
            };
        } catch (Throwable ignored) {}

        // MC 26.3+: randomState.sampleBlockValueUncached(router.chunkSurfaceLevel(), x, 0, z)
        try {
            var routerField = RandomState.class.getDeclaredField("router");
            routerField.setAccessible(true);
            Object router = routerField.get(randomState);
            Class<?> dfClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.DensityFunction");
            MethodHandle surfMh = lookup.findVirtual(router.getClass(), "chunkSurfaceLevel", MethodType.methodType(dfClass));
            Object surfFn = surfMh.invoke(router);
            MethodHandle sampleMh = lookup.findVirtual(RandomState.class, "sampleBlockValueUncached",
                MethodType.methodType(float.class, dfClass, int.class, int.class, int.class)).bindTo(randomState).bindTo(surfFn);
            return (bx, bz) -> {
                try {
                    return (int) Math.floor((float) sampleMh.invoke(bx, 0, bz));
                } catch (Throwable t) {
                    return Integer.MIN_VALUE;
                }
            };
        } catch (Throwable ignored) {}

        return null;
    }

    private static MethodHandle resolveFillFromNoise26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "fillFromNoise",
                MethodType.methodType(CompletableFuture.class, Blender.class, RandomState.class, StructureManager.class, ChunkAccess.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBuildSurface26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "buildSurface",
                MethodType.methodType(void.class, ChunkAccess.class, WorldGenerationContext.class, RandomState.class,
                    StructureManager.class, BiomeManager.class, Registry.class, Blender.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBuildTerrain26_3() {
        try {
            Class<?> wgr = Class.forName("net.minecraft.server.level.WorldGenRegion");
            return MethodHandles.publicLookup().findVirtual(
                NoiseBasedChunkGenerator.class, "buildTerrain",
                MethodType.methodType(CompletableFuture.class, ChunkAccess.class, Blender.class, RandomState.class,
                    StructureManager.class, BiomeManager.class, wgr, Set.class)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveClimateSampler26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                RandomState.class, "sampler", MethodType.methodType(Climate.Sampler.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveClimateSampler26_3() {
        try {
            Class<?> ctxClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
            return MethodHandles.publicLookup().findVirtual(
                RandomState.class, "createClimateSampler", MethodType.methodType(Climate.Sampler.class, ctxClass)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static Object resolveEmptySamplerContext() {
        try {
            Class<?> ctxClass = Class.forName("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
            for (String field : new String[]{"EMPTY", "DEFAULT"}) {
                try {
                    return ctxClass.getField(field).get(null);
                } catch (NoSuchFieldException ignored) {}
            }
            for (var m : ctxClass.getMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == ctxClass) {
                    return m.invoke(null);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static MethodHandle resolveBiomeGet26_1() {
        try {
            return MethodHandles.publicLookup().findVirtual(
                BiomeSource.class, "getNoiseBiome",
                MethodType.methodType(Holder.class, int.class, int.class, int.class, Climate.Sampler.class)
            );
        } catch (NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBiomeResolver26_3() {
        try {
            Class<?> resolverClass = Class.forName("net.minecraft.world.level.biome.BiomeResolver");
            return MethodHandles.publicLookup().findVirtual(
                BiomeSource.class, "createUncachedResolver",
                MethodType.methodType(resolverClass, RandomState.class)
            );
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException e) {
            return null;
        }
    }

    private static MethodHandle resolveBiomeManagerWithSource() {
        var lookup = MethodHandles.publicLookup();
        for (String ifaceName : new String[]{
            "net.minecraft.world.level.biome.BiomeManager$NoiseBiomeSource",
            "net.minecraft.world.level.biome.BiomeResolver"
        }) {
            try {
                Class<?> iface = Class.forName(ifaceName);
                MethodHandle mh = lookup.findVirtual(
                    BiomeManager.class, "withDifferentSource",
                    MethodType.methodType(BiomeManager.class, iface)
                );
                return mh.asType(MethodType.methodType(BiomeManager.class, BiomeManager.class, ChunkAccess.class));
            } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException ignored) {}
        }
        return null;
    }
}
