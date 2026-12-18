package dev.skyhorizons.nms;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.bukkit.craftbukkit.generator.CustomChunkGenerator;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.lang.invoke.MethodType.methodType;

/** Cross-version (MC 26.1–26.4) worldgen reflection bridge. */
public final class NmsWorldGen {
    private static final Class<?> WGR_CLS = ReflectionKit.findClass("net.minecraft.server.level.WorldGenRegion");
    private static final Class<?> SAMPLER_CTX_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.densityfunction.SamplerContext");
    private static final Class<?> BIOME_RESOLVER_CLS = ReflectionKit.findClass("net.minecraft.world.level.biome.BiomeResolver");

    private static final MethodHandle NOISE_FILL_26_1 = ReflectionKit.findVirtual(NoiseBasedChunkGenerator.class,
        methodType(CompletableFuture.class, Blender.class, RandomState.class, StructureManager.class, ChunkAccess.class), "fillFromNoise");
    private static final MethodHandle NOISE_SURFACE_26_1 = ReflectionKit.findVirtual(NoiseBasedChunkGenerator.class,
        methodType(void.class, ChunkAccess.class, WorldGenerationContext.class, RandomState.class, StructureManager.class, BiomeManager.class, Registry.class, Blender.class), "buildSurface");
    private static final MethodHandle NOISE_TERRAIN_26_3 = WGR_CLS == null ? null : ReflectionKit.findVirtual(NoiseBasedChunkGenerator.class,
        methodType(CompletableFuture.class, ChunkAccess.class, Blender.class, RandomState.class, StructureManager.class, BiomeManager.class, WGR_CLS, Set.class), "buildTerrain");
    private static final MethodHandle CLIMATE_SAMPLER_26_1 = ReflectionKit.findVirtual(RandomState.class, methodType(Climate.Sampler.class), "sampler");
    private static final MethodHandle CLIMATE_SAMPLER_26_3 = SAMPLER_CTX_CLS == null ? null : ReflectionKit.findVirtual(
        RandomState.class, methodType(Climate.Sampler.class, SAMPLER_CTX_CLS), "createClimateSampler");
    private static final Object EMPTY_SAMPLER_CONTEXT = resolveEmptySamplerContext();
    private static final MethodHandle BIOME_GET_26_1 = ReflectionKit.findVirtual(BiomeSource.class,
        methodType(Holder.class, int.class, int.class, int.class, Climate.Sampler.class), "getNoiseBiome");
    private static final MethodHandle BIOME_RESOLVER_26_3 = BIOME_RESOLVER_CLS == null ? null : ReflectionKit.findVirtual(
        BiomeSource.class, methodType(BIOME_RESOLVER_CLS, RandomState.class), "createUncachedResolver");
    private static final MethodHandle BIOME_MANAGER_WITH_SOURCE = resolveBiomeManagerWithSource();

    private static final MethodHandle STRUCT_GEN_26_1 = ReflectionKit.findVirtual(Structure.class,
        methodType(StructureStart.class, Holder.class, ResourceKey.class, RegistryAccess.class, ChunkGenerator.class,
            BiomeSource.class, RandomState.class, StructureTemplateManager.class, long.class, ChunkPos.class, int.class, LevelHeightAccessor.class, Predicate.class), "generate");
    private static final MethodHandle STRUCT_GEN_26_3 = ReflectionKit.findVirtual(Structure.class,
        methodType(StructureStart.class, Holder.class, ResourceKey.class, RegistryAccess.class, ChunkGenerator.class,
            BiomeSource.class, Climate.Sampler.class, RandomState.class, StructureTemplateManager.class, long.class, ChunkPos.class, int.class, LevelHeightAccessor.class, Predicate.class), "generate");
    private static final MethodHandle IS_STRUCTURE_CHUNK = ReflectionKit.findVirtual(StructurePlacement.class,
        methodType(boolean.class, ChunkGeneratorStructureState.class, int.class, int.class), "isStructureChunk");
    private static final MethodHandle PLACE_FEATURE = ReflectionKit.findVirtual(PlacedFeature.class,
        methodType(boolean.class, WorldGenLevel.class, ChunkGenerator.class, RandomSource.class, BlockPos.class), "placeWithBiomeCheck", "place");

    public static final boolean HAS_NOISE_3D_26_1 = NOISE_FILL_26_1 != null && NOISE_SURFACE_26_1 != null;
    public static final boolean HAS_NOISE_3D_26_3 = NOISE_TERRAIN_26_3 != null;
    public static final boolean HAS_NOISE_3D = HAS_NOISE_3D_26_1 || HAS_NOISE_3D_26_3;
    public static final boolean HAS_STRUCTURE_GEN_26_1 = STRUCT_GEN_26_1 != null && IS_STRUCTURE_CHUNK != null;
    public static final boolean HAS_STRUCTURE_GEN_26_3 = STRUCT_GEN_26_3 != null && IS_STRUCTURE_CHUNK != null;
    public static final boolean HAS_PLACE_FEATURE = PLACE_FEATURE != null;

    private NmsWorldGen() {}

    @FunctionalInterface
    public interface QuartBiomeLookup { Holder<Biome> getNoiseBiome(int qx, int qy, int qz); }

    @SuppressWarnings("unchecked")
    public static boolean runNoiseAndSurface(
        NoiseBasedChunkGenerator noiseGenerator, WorldGenerationContext genContext, RandomState randomState,
        BiomeManager baseBiomeManager, Registry<Biome> biomeRegistry, ProtoChunk proto, StructureManager sm, int cx, int cz
    ) {
        try {
            if (HAS_NOISE_3D_26_1) {
                ((CompletableFuture<ChunkAccess>) NOISE_FILL_26_1.invoke(noiseGenerator, Blender.empty(), randomState, sm, proto)).join();
                NOISE_SURFACE_26_1.invoke(noiseGenerator, proto, genContext, randomState, sm, biomeManagerForChunk(baseBiomeManager, proto), biomeRegistry, Blender.empty());
                return true;
            }
            if (HAS_NOISE_3D_26_3) {
                ((CompletableFuture<ChunkAccess>) NOISE_TERRAIN_26_3.invoke(
                    noiseGenerator, proto, Blender.empty(), randomState, sm, biomeManagerForChunk(baseBiomeManager, proto), null, new HashSet<Holder<Biome>>())).join();
                return true;
            }
            return false;
        } catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { throw new IllegalStateException("Noise surface synthesis failed for " + cx + "," + cz, t); }
    }

    public static ChunkGenerator unwrapGenerator(ChunkGenerator gen) {
        for (int depth = 0; gen instanceof CustomChunkGenerator custom && depth < 4; depth++) {
            ChunkGenerator delegate = custom.getDelegate();
            if (delegate == null || delegate == gen) break;
            gen = delegate;
        }
        return gen;
    }

    public static Climate.Sampler resolveSampler(RandomState randomState) {
        try {
            if (CLIMATE_SAMPLER_26_1 != null) return (Climate.Sampler) CLIMATE_SAMPLER_26_1.invoke(randomState);
            if (CLIMATE_SAMPLER_26_3 != null && EMPTY_SAMPLER_CONTEXT != null) {
                return (Climate.Sampler) CLIMATE_SAMPLER_26_3.invoke(randomState, EMPTY_SAMPLER_CONTEXT);
            }
        } catch (Error e) { throw e; } catch (Throwable ignored) {}
        return null;
    }

    @SuppressWarnings("unchecked")
    public static QuartBiomeLookup resolveNoiseBiomeSource(BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler) {
        if (BIOME_GET_26_1 != null && sampler != null) {
            return (qx, qy, qz) -> {
                try { return (Holder<Biome>) BIOME_GET_26_1.invoke(biomeSource, qx, qy, qz, sampler); }
                catch (RuntimeException | Error e) { throw e; }
                catch (Throwable t) { throw new IllegalStateException(t); }
            };
        }
        if (BIOME_RESOLVER_26_3 != null) {
            try {
                Object resolver = BIOME_RESOLVER_26_3.invoke(biomeSource, randomState);
                MethodHandle getMethod = ReflectionKit.findVirtual(resolver.getClass(), methodType(Holder.class, int.class, int.class, int.class), "getNoiseBiome");
                if (getMethod == null) return null;
                MethodHandle bound = getMethod.bindTo(resolver);
                return (qx, qy, qz) -> {
                    try { return (Holder<Biome>) bound.invoke(qx, qy, qz); }
                    catch (RuntimeException | Error e) { throw e; }
                    catch (Throwable t) { throw new IllegalStateException(t); }
                };
            } catch (Error e) { throw e; } catch (Throwable ignored) {}
        }
        return null;
    }

    public static BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk) {
        if (BIOME_MANAGER_WITH_SOURCE == null) return base;
        try { return (BiomeManager) BIOME_MANAGER_WITH_SOURCE.invokeExact(base, chunk); }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable t) { return base; }
    }

    public static IntBinaryOperator resolveSurfaceEstimator(RandomState randomState) {
        if (randomState == null) return null;
        try {
            Class<?> routerCls = ReflectionKit.findClass("net.minecraft.world.level.levelgen.NoiseRouter");
            Class<?> dfCls = ReflectionKit.findClass("net.minecraft.world.level.levelgen.DensityFunction");
            Class<?> ctxIface = ReflectionKit.findClass("net.minecraft.world.level.levelgen.DensityFunction$FunctionContext");
            Class<?> singleCtx = ReflectionKit.findClass("net.minecraft.world.level.levelgen.DensityFunction$SinglePointContext");
            if (routerCls != null && dfCls != null && ctxIface != null && singleCtx != null) {
                MethodHandle routerMh = ReflectionKit.findVirtual(RandomState.class, methodType(routerCls), "router");
                MethodHandle ctxCtor = ReflectionKit.findConstructor(singleCtx, methodType(void.class, int.class, int.class, int.class));
                MethodHandle computeBase = ReflectionKit.findVirtual(dfCls, methodType(double.class, ctxIface), "compute");
                if (routerMh != null && ctxCtor != null && computeBase != null) {
                    Object router = routerMh.invoke(randomState);
                    MethodHandle prelimMh = router == null ? null : ReflectionKit.findVirtual(router.getClass(), methodType(dfCls), "preliminarySurfaceLevel");
                    Object prelimFn = prelimMh == null ? null : prelimMh.invoke(router);
                    if (prelimFn != null) {
                        MethodHandle computeMh = computeBase.bindTo(prelimFn);
                        return (bx, bz) -> {
                            try { return (int) Math.floor((double) computeMh.invoke(ctxCtor.invoke(bx, 0, bz))); }
                            catch (Error e) { throw e; } catch (Throwable t) { return Integer.MIN_VALUE; }
                        };
                    }
                }
            }
        } catch (Error e) { throw e; } catch (Throwable ignored) {}
        try {
            var routerField = RandomState.class.getDeclaredField("router");
            routerField.setAccessible(true);
            Object router = routerField.get(randomState);
            Class<?> dfCls = ReflectionKit.findClass("net.minecraft.world.level.levelgen.densityfunction.DensityFunction");
            if (router != null && dfCls != null) {
                MethodHandle surfMh = ReflectionKit.findVirtual(router.getClass(), methodType(dfCls), "chunkSurfaceLevel");
                MethodHandle sampleBase = ReflectionKit.findVirtual(RandomState.class,
                    methodType(float.class, dfCls, int.class, int.class, int.class), "sampleBlockValueUncached");
                Object surfFn = surfMh == null ? null : surfMh.invoke(router);
                if (surfFn != null && sampleBase != null) {
                    MethodHandle sampleMh = sampleBase.bindTo(randomState).bindTo(surfFn);
                    return (bx, bz) -> {
                        try { return (int) Math.floor((float) sampleMh.invoke(bx, 0, bz)); }
                        catch (Error e) { throw e; } catch (Throwable t) { return Integer.MIN_VALUE; }
                    };
                }
            }
        } catch (Error e) { throw e; } catch (Throwable ignored) {}
        return null;
    }

    public static boolean isStructureChunk(StructurePlacement placement, ChunkGeneratorStructureState state, int cx, int cz) {
        if (IS_STRUCTURE_CHUNK == null) return false;
        try { return (boolean) IS_STRUCTURE_CHUNK.invoke(placement, state, cx, cz); } catch (Error e) { throw e; } catch (Throwable t) { return false; }
    }

    public static StructureStart generateStructure(
        Holder<Structure> holder, ResourceKey<?> dimension, RegistryAccess registries, ChunkGenerator generator,
        BiomeSource biomeSource, Climate.Sampler climateSampler, RandomState randomState, StructureTemplateManager templates,
        long seed, ChunkPos pos, LevelHeightAccessor height, Predicate<Holder<Biome>> biomePred
    ) {
        try {
            Structure structure = holder.value();
            if (STRUCT_GEN_26_1 != null) {
                return (StructureStart) STRUCT_GEN_26_1.invoke(structure, holder, dimension, registries, generator,
                    biomeSource, randomState, templates, seed, pos, 0, height, biomePred);
            }
            if (STRUCT_GEN_26_3 != null && climateSampler != null) {
                return (StructureStart) STRUCT_GEN_26_3.invoke(structure, holder, dimension, registries, generator,
                    biomeSource, climateSampler, randomState, templates, seed, pos, 0, height, biomePred);
            }
        } catch (Error e) { throw e; } catch (Throwable ignored) {}
        return null;
    }

    public static StructureTemplateManager resolveTemplateManager(ServerLevel level) {
        MethodHandle mh = ReflectionKit.findVirtual(ServerLevel.class, methodType(StructureTemplateManager.class), "getStructureTemplateManager", "getStructureManager");
        if (mh == null) return null;
        try { return (StructureTemplateManager) mh.invoke(level); } catch (Error e) { throw e; } catch (Throwable ignored) { return null; }
    }

    public static boolean placeFeature(PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        if (PLACE_FEATURE == null) return false;
        try { return (boolean) PLACE_FEATURE.invoke(feature, level, generator, random, origin); } catch (Error e) { throw e; } catch (Throwable ignored) { return false; }
    }

    @SuppressWarnings("unchecked")
    public static List<FeatureSorter.StepFeatureData> readFeaturesPerStep(ChunkGenerator generator) {
        for (Class<?> cls = generator.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (!f.getName().equals("featuresPerStep") && !Supplier.class.isAssignableFrom(f.getType())) continue;
                try {
                    f.setAccessible(true);
                    if (f.get(generator) instanceof Supplier<?> sup && sup.get() instanceof List<?> list
                        && (list.isEmpty() || list.getFirst() instanceof FeatureSorter.StepFeatureData)) {
                        return (List<FeatureSorter.StepFeatureData>) list;
                    }
                } catch (Error e) { throw e; } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static Object resolveEmptySamplerContext() {
        if (SAMPLER_CTX_CLS == null) return null;
        Object val = ReflectionKit.readStaticField(SAMPLER_CTX_CLS, "EMPTY", "DEFAULT");
        if (val != null) return val;
        for (var m : SAMPLER_CTX_CLS.getMethods()) {
            if (m.getParameterCount() == 0 && m.getReturnType() == SAMPLER_CTX_CLS) {
                try { return m.invoke(null); } catch (Error e) { throw e; } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private static MethodHandle resolveBiomeManagerWithSource() {
        for (String name : new String[]{"net.minecraft.world.level.biome.BiomeManager$NoiseBiomeSource", "net.minecraft.world.level.biome.BiomeResolver"}) {
            Class<?> iface = ReflectionKit.findClass(name);
            if (iface == null) continue;
            MethodHandle mh = ReflectionKit.findVirtualAs(BiomeManager.class,
                methodType(BiomeManager.class, iface), methodType(BiomeManager.class, BiomeManager.class, ChunkAccess.class), "withDifferentSource");
            if (mh != null) return mh;
        }
        return null;
    }
}
