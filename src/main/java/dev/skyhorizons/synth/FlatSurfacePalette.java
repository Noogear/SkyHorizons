package dev.skyhorizons.synth;

import dev.skyhorizons.codec.FlatSectionEncoder;
import dev.skyhorizons.nms.FlatSurfaceEngine;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Compile-time core material metadata table (slots {@code 0..15}) and per-biome descriptor cache
 * binding {@link FlatSurfaceEngine.BiomeHandle}, {@link FeatureStampLibrary.BiomePlan}, and
 * pre-encoded 0-bit single-biome wire bytes — zero hardcoded biome names.
 */
final class FlatSurfacePalette {
    static final int MAT_AIR = 0;
    static final int MAT_STONE = 1;
    static final int MAT_WATER = 2;
    static final int MAT_GRASS = 3;
    static final int MAT_SNOWY_GRASS = 4;
    static final int MAT_DIRT = 5;
    static final int MAT_SAND = 6;
    static final int MAT_SANDSTONE = 7;
    static final int MAT_GRAVEL = 8;
    static final int MAT_SNOW = 9;
    static final int MAT_ICE = 10;
    static final int MAT_MYCELIUM = 11;
    static final int MAT_PODZOL = 12;
    static final int MAT_MUD = 13;
    static final int MAT_SNOW_BLOCK = 14;
    static final int MAT_PACKED_ICE = 15;
    static final int FIXED_MAT_COUNT = 16;

    /** Pre-resolved immutable per-biome descriptor eliminating hot-path multi-map lookups. */
    static final class BiomeSpec {
        static final BiomeSpec UNSUPPORTED = new BiomeSpec(
            false, null, FeatureStampLibrary.BiomePlan.UNSUPPORTED, 0, null
        );

        final boolean supported;
        final FlatSurfaceEngine.BiomeHandle surfaceHandle;
        final FeatureStampLibrary.BiomePlan stampPlan;
        final int biomeRegistryId;
        final byte[] singleBiomeWire;

        BiomeSpec(
            boolean supported,
            FlatSurfaceEngine.BiomeHandle surfaceHandle,
            FeatureStampLibrary.BiomePlan stampPlan,
            int biomeRegistryId,
            byte[] singleBiomeWire
        ) {
            this.supported = supported;
            this.surfaceHandle = surfaceHandle;
            this.stampPlan = stampPlan;
            this.biomeRegistryId = biomeRegistryId;
            this.singleBiomeWire = singleBiomeWire;
        }
    }

    private final Registry<Biome> biomeRegistry;
    private final FlatSurfaceEngine surfaceEngine;
    private final FeatureStampLibrary stampLibrary;
    private final ConcurrentHashMap<Biome, BiomeSpec> biomeSpecCache = new ConcurrentHashMap<>(32);

    // Pre-resolved world-constant core material metadata (0..15) copied once per worker thread
    private final BlockState[] coreStates = new BlockState[FIXED_MAT_COUNT];
    private final int[] coreGlobalIds = new int[FIXED_MAT_COUNT];
    private final boolean[] coreIsFluid = new boolean[FIXED_MAT_COUNT];
    private final boolean[] coreIsOccluding = new boolean[FIXED_MAT_COUNT];
    private final boolean[] coreIsBuriedOccludable = new boolean[FIXED_MAT_COUNT];
    private final boolean[] coreIsReplaceable = new boolean[FIXED_MAT_COUNT];
    private final byte[] coreLightEmission = new byte[FIXED_MAT_COUNT];
    final boolean coreAnyEmitter;

    FlatSurfacePalette(
        Registry<Biome> biomeRegistry,
        WorldTopology topology,
        FlatSurfaceEngine surfaceEngine,
        FeatureStampLibrary stampLibrary
    ) {
        this.biomeRegistry = biomeRegistry;
        this.surfaceEngine = surfaceEngine;
        this.stampLibrary = stampLibrary;

        coreStates[MAT_AIR] = Blocks.AIR.defaultBlockState();
        coreStates[MAT_STONE] = topology.defaultBlock();
        coreStates[MAT_WATER] = topology.defaultFluid();
        coreStates[MAT_GRASS] = Blocks.GRASS_BLOCK.defaultBlockState();
        coreStates[MAT_SNOWY_GRASS] = Blocks.GRASS_BLOCK.defaultBlockState().setValue(BlockStateProperties.SNOWY, true);
        coreStates[MAT_DIRT] = Blocks.DIRT.defaultBlockState();
        coreStates[MAT_SAND] = Blocks.SAND.defaultBlockState();
        coreStates[MAT_SANDSTONE] = Blocks.SANDSTONE.defaultBlockState();
        coreStates[MAT_GRAVEL] = Blocks.GRAVEL.defaultBlockState();
        coreStates[MAT_SNOW] = Blocks.SNOW.defaultBlockState();
        coreStates[MAT_ICE] = Blocks.ICE.defaultBlockState();
        coreStates[MAT_MYCELIUM] = Blocks.MYCELIUM.defaultBlockState();
        coreStates[MAT_PODZOL] = Blocks.PODZOL.defaultBlockState();
        coreStates[MAT_MUD] = Blocks.MUD.defaultBlockState();
        coreStates[MAT_SNOW_BLOCK] = Blocks.SNOW_BLOCK.defaultBlockState();
        coreStates[MAT_PACKED_ICE] = Blocks.PACKED_ICE.defaultBlockState();

        boolean emitter = false;
        for (int i = 0; i < FIXED_MAT_COUNT; i++) {
            BlockState st = coreStates[i];
            coreGlobalIds[i] = Block.BLOCK_STATE_REGISTRY.getId(st);
            coreIsFluid[i] = !st.getFluidState().isEmpty();
            boolean occ = !st.isAir() && st.canOcclude();
            coreIsOccluding[i] = occ;
            int emit = st.getLightEmission();
            coreLightEmission[i] = (byte) emit;
            if (emit > 0) emitter = true;
            coreIsBuriedOccludable[i] = occ && emit == 0 && !NmsBridge.INSTANCE.isConditionallyFullOpaque(st);
            coreIsReplaceable[i] = (i == MAT_AIR || i == MAT_SNOW);
        }
        this.coreAnyEmitter = emitter;
    }

    void seedCoreInto(FlatChunkCompiler.Scratch cs) {
        System.arraycopy(coreStates, 0, cs.states, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreGlobalIds, 0, cs.globalIds, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreIsFluid, 0, cs.isFluid, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreIsOccluding, 0, cs.isOccluding, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreIsBuriedOccludable, 0, cs.isBuriedOccludable, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreIsReplaceable, 0, cs.isReplaceable, 0, FIXED_MAT_COUNT);
        System.arraycopy(coreLightEmission, 0, cs.lightEmission, 0, FIXED_MAT_COUNT);
    }

    BiomeSpec specFor(Holder<Biome> holder) {
        Biome biome = holder.value();
        BiomeSpec cached = biomeSpecCache.get(biome);
        if (cached != null) return cached;
        BiomeSpec built = buildBiomeSpec(holder, biome);
        BiomeSpec raced = biomeSpecCache.putIfAbsent(biome, built);
        return raced != null ? raced : built;
    }

    private BiomeSpec buildBiomeSpec(Holder<Biome> holder, Biome biome) {
        FlatSurfaceEngine.BiomeHandle surfaceHandle = surfaceEngine.resolveBiome(holder);
        if (surfaceHandle == null || !surfaceHandle.supported()) {
            return BiomeSpec.UNSUPPORTED;
        }
        FeatureStampLibrary.BiomePlan plan = stampLibrary != null
            ? stampLibrary.planForBiome(biome)
            : FeatureStampLibrary.BiomePlan.EMPTY_SUPPORTED;
        if (!plan.supported) return BiomeSpec.UNSUPPORTED;

        int regId = biomeRegistry.getId(biome);
        byte[] wire = FlatSectionEncoder.encodeSingleBiomeWire(regId);
        return new BiomeSpec(true, surfaceHandle, plan, regId, wire);
    }
}
