package dev.skyhorizons.nms.v26_3;

import ca.spottedleaf.moonrise.patches.fast_palette.FastHashMapPalette;
import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.nms.FlatSurfaceEngine;
import dev.skyhorizons.nms.MacroDensitySampler;
import dev.skyhorizons.nms.NmsBridge;
import dev.skyhorizons.nms.ReflectionKit;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import net.minecraft.world.level.levelgen.placement.RepeatingPlacement;
import net.minecraft.world.level.levelgen.placement.SurfaceWaterDepthFilter;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;

import static java.lang.invoke.MethodType.methodType;

/** Native MC 26.3+ NMS bridge: direct typed APIs with only 2 private MethodHandles + 1 private VarHandle. */
public final class Bridge26_3 extends NmsBridge {
    private static final SamplerContext EMPTY_SAMPLER_CTX = SamplerContext.builder().build();
    private static final VarHandle ROUTER_FIELD = ReflectionKit.findPrivateField(RandomState.class, NoiseRouter.class, "router");
    private static final MethodHandle CREATE_NOISE_CHUNK = ReflectionKit.findPrivateMethod(
        NoiseBasedChunkGenerator.class,
        methodType(NoiseChunk.class, ChunkAccess.class, StructureManager.class, Blender.class, RandomState.class, NoiseSettings.class),
        "createNoiseChunk"
    );
    private static final MethodHandle DO_FILL = ReflectionKit.findPrivateMethod(
        NoiseBasedChunkGenerator.class, methodType(void.class, NoiseChunk.class, ChunkAccess.class), "doFill"
    );

    @Override
    public boolean runNoiseAndSurface(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, WorldGenerationContext genContext,
        RandomState randomState, BiomeManager baseBiomeManager, Registry<Biome> biomeRegistry,
        ProtoChunk proto, StructureManager sm, int cx, int cz, Set<Holder<Biome>> possibleBiomes
    ) {
        return runNoiseChunk(level, noiseGenerator, randomState, baseBiomeManager, proto, sm, cx, cz, possibleBiomes, true);
    }

    @Override
    public boolean runSurfaceOnly(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, RandomState randomState,
        BiomeManager baseBiomeManager, ProtoChunk proto, StructureManager sm,
        int cx, int cz, Set<Holder<Biome>> possibleBiomes
    ) {
        return runNoiseChunk(level, noiseGenerator, randomState, baseBiomeManager, proto, sm, cx, cz, possibleBiomes, false);
    }

    private boolean runNoiseChunk(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, RandomState randomState,
        BiomeManager baseBiomeManager, ProtoChunk proto, StructureManager sm,
        int cx, int cz, Set<Holder<Biome>> possibleBiomes, boolean fillNoise
    ) {
        if (CREATE_NOISE_CHUNK == null || (fillNoise && DO_FILL == null)) return false;
        try {
            NoiseGeneratorSettings genSettings = noiseGenerator.generatorSettings().value();
            NoiseSettings noiseSettings = genSettings.noiseSettings().clampToHeightAccessor(proto.getHeightAccessorForGeneration());
            if (noiseSettings.height() <= 0) return true;
            // MC 26.3 BiomeCondition compiles empty (non-null) possibleBiomes to () -> false;
            // coerce empty set to null so dynamic biome checks run, while non-empty real sets enable compile-time pruning.
            Set<Holder<Biome>> effectiveBiomes = (possibleBiomes != null && !possibleBiomes.isEmpty()) ? possibleBiomes : null;
            try (NoiseChunk noiseChunk = (NoiseChunk) CREATE_NOISE_CHUNK.invokeExact(
                noiseGenerator, (ChunkAccess) proto, sm, Blender.empty(), randomState, noiseSettings)) {
                if (fillNoise) {
                    DensityVolume vol = noiseChunk.volume();
                    int lo = Math.max(0, proto.getSectionIndex(vol.minBlockY()));
                    int hi = Math.min(proto.getSectionsCount() - 1, proto.getSectionIndex(vol.maxBlockY()));
                    for (int i = hi; i >= lo; i--) proto.getSection(i).acquire();
                    try {
                        DO_FILL.invokeExact(noiseGenerator, noiseChunk, (ChunkAccess) proto);
                    } finally {
                        for (int i = hi; i >= lo; i--) proto.getSection(i).release();
                    }
                }
                WorldGenerationContext surfCtx = new WorldGenerationContext(
                    noiseGenerator, proto.getHeightAccessorForGeneration(), level
                );
                randomState.surfaceSystem().buildSurface(
                    randomState,
                    baseBiomeManager.withDifferentSource(proto),
                    surfCtx,
                    proto,
                    noiseChunk,
                    genSettings.materialRule().value(),
                    effectiveBiomes
                );
            }
            return true;
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Noise surface synthesis failed for " + cx + "," + cz, t);
        }
    }

    @Override
    public Climate.Sampler resolveSampler(RandomState randomState) { return randomState.createClimateSampler(EMPTY_SAMPLER_CTX); }

    @Override
    public QuartBiomeLookup resolveNoiseBiomeSource(BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler) {
        return biomeSource.createUncachedResolver(randomState)::getNoiseBiome;
    }

    @Override
    public BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk) { return base.withDifferentSource(chunk); }

    @Override
    public IntBinaryOperator resolveSurfaceEstimator(RandomState randomState) {
        if (randomState == null || ROUTER_FIELD == null) return null;
        NoiseRouter router = (NoiseRouter) ROUTER_FIELD.get(randomState);
        DensityFunction surfFn = router != null ? router.chunkSurfaceLevel() : null;
        return surfFn == null ? null : (bx, bz) -> (int) Math.floor(randomState.sampleBlockValueUncached(surfFn, bx, 0, bz));
    }

    @Override
    public MacroDensitySampler createMacroDensitySampler(
        ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState, boolean hasCeiling
    ) {
        return HorizonDensity26_3.tryCreate(generator, randomState, hasCeiling);
    }

    @Override
    public FlatSurfaceEngine createFlatSurfaceEngine(
        ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState,
        int minY, int seaLevel, BlockState defaultBlock
    ) {
        return HorizonSurface26_3.tryCreate(level, generator, randomState, minY, defaultBlock);
    }

    @Override
    public boolean isStructureChunk(StructurePlacement placement, ChunkGeneratorStructureState state, int cx, int cz) {
        return placement.isStructureChunk(state, cx, cz);
    }

    @Override
    @SuppressWarnings("unchecked")
    public StructureStart generateStructure(
        Holder<Structure> holder, ResourceKey<?> dimension, RegistryAccess registries, ChunkGenerator generator,
        BiomeSource biomeSource, Climate.Sampler climateSampler, RandomState randomState,
        StructureTemplateManager templates, long seed, ChunkPos pos, LevelHeightAccessor height, Predicate<Holder<Biome>> biomePred
    ) {
        if (climateSampler == null) return null;
        return holder.value().generate(
            holder, (ResourceKey<Level>) dimension, registries, generator,
            biomeSource, climateSampler, randomState, templates, seed, pos, 0, height, biomePred
        );
    }

    @Override
    public boolean placeFeature(PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return new FeaturePlacer(level, generator).placeWithBiomeCheck(feature, random, origin);
    }

    @Override
    public boolean placeRawFeature(PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return feature.feature().value().place(level, generator, random, origin);
    }

    @Override
    public int evaluateFeatureAttempts(PlacedFeature feature, RandomSource random, BlockPos origin) {
        int count = 1;
        List<PlacementModifier> mods = feature.placement();
        for (int i = 0, n = mods.size(); i < n; i++) {
            PlacementModifier mod = mods.get(i);
            if (mod instanceof RarityFilter rf) {
                if (random.nextFloat() >= 1.0F / rf.chance()) return 0;
            } else if (mod instanceof RepeatingPlacement rp) {
                int c = rp.count(random, origin);
                if (c <= 0) return 0;
                count = Math.min(24, count * c);
            } else if (mod instanceof CountOnEveryLayerPlacement clp) {
                int c = clp.count().sample(random);
                if (c <= 0) return 0;
                count = Math.min(24, count * c);
            }
        }
        return count;
    }

    @Override
    public int featureMaxWaterDepth(PlacedFeature feature) {
        List<PlacementModifier> mods = feature.placement();
        for (int i = 0, n = mods.size(); i < n; i++) {
            if (mods.get(i) instanceof SurfaceWaterDepthFilter swd) {
                return swd.maxWaterDepth();
            }
        }
        return 0;
    }

    @Override
    public StructureTemplateManager resolveTemplateManager(ServerLevel level) { return level.getStructureTemplateManager(); }

    @Override
    public Object unwrapFeature(Object elem) { return elem instanceof Holder<?> h ? h.value() : elem; }

    @Override
    public long chunkKey(ClientboundLevelChunkWithLightPacket packet) { return ChunkKeys.pack(packet.x(), packet.z()); }

    @Override
    public ClientboundLoginPacket withRadius(ClientboundLoginPacket l, int radius) {
        return new ClientboundLoginPacket(
            l.playerId(), l.hardcore(), l.levels(), l.maxPlayers(), radius, l.simulationDistance(),
            l.reducedDebugInfo(), l.showDeathScreen(), l.doLimitedCrafting(), l.commonPlayerSpawnInfo(), l.onlineMode(), l.enforcesSecureChat()
        );
    }

    @Override
    public void writeLight(
        RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
        List<byte[]> skyLayers, List<byte[]> blockLayers
    ) {
        ClientboundLightUpdatePacketData.STREAM_CODEC.encode(
            out, new ClientboundLightUpdatePacketData(sky, block, darkSky, darkBlock, skyLayers, blockLayers)
        );
    }

    @Override
    public Vec3 vehiclePosition(ServerboundMoveVehiclePacket packet) { return packet.movingTo().position(); }

    @Override
    public Object[] fastPalette(PalettedContainer.Data<?> data) { return null; }

    @Override
    public BlockState fastPaletteValue(Palette<BlockState> palette, Object[] fastArr, int slot) {
        if (palette instanceof FastHashMapPalette<BlockState> fhp) {
            return fhp.directValueFor(slot);
        }
        return palette.valueFor(slot);
    }

    @Override public Class<?> inboundSwingClass() { return ServerboundPunchPacket.class; }
    @Override public Class<?> outboundSwingClass() { return ClientboundSwingAnimationPacket.class; }
    @Override public int nextEntityId(ServerLevel level) { return level.getNextEntityId(); }
    @Override public IntList removeEntityIds(ClientboundRemoveEntitiesPacket packet) { return packet.entityIds(); }
    @Override public boolean isPlayer(ClientboundAddEntityPacket packet) { return packet.getType() == EntityTypes.PLAYER; }

    @Override
    public ClientboundAddEntityPacket addEntity(int replicaId, UUID uuid, double x, double y, double z, float pitch, float yaw, float headYaw) {
        return new ClientboundAddEntityPacket(replicaId, uuid, x, y, z, pitch, yaw, EntityTypes.PLAYER, 0, Vec3.ZERO, headYaw);
    }

    @Override
    public ClientboundEntityPositionSyncPacket positionSync(int replicaId, double x, double y, double z, float yaw, float pitch, float headYaw, boolean onGround) {
        return new ClientboundEntityPositionSyncPacket(replicaId, PositionPath.of(new Vec3(x, y, z)), yaw, pitch, onGround);
    }

    @Override
    public Packet<?> tryRelativeMove(int replicaId, VecDeltaCodec codec, Vec3 targetPos, boolean rotChanged, byte yawByte, byte pitchByte, boolean onGround) {
        VecDelta delta = codec.tryEncode(targetPos);
        if (delta == null) return null;
        codec.setBase(codec.decode(codec.encodeX(targetPos), codec.encodeY(targetPos), codec.encodeZ(targetPos)));
        return rotChanged
            ? new ClientboundMoveEntityPacket.PosRot(replicaId, delta, yawByte, pitchByte, onGround)
            : new ClientboundMoveEntityPacket.Pos(replicaId, delta, onGround);
    }

    @Override
    public int inboundSwingHand(Object msg) { return msg instanceof ServerboundPunchPacket ? 0 : -1; }

    @Override
    public int outboundSelfSwingHand(Object msg, int selfEntityId) {
        if (selfEntityId < 0 || !(msg instanceof ClientboundSwingAnimationPacket swing) || swing.entityId() != selfEntityId) return -1;
        return swing.hand() == InteractionHand.OFF_HAND ? 1 : 0;
    }

    @Override
    public Packet<? super ClientGamePacketListener> swingPacket(int replicaId, boolean offHand) {
        return new ClientboundSwingAnimationPacket(replicaId, offHand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT);
    }
}
