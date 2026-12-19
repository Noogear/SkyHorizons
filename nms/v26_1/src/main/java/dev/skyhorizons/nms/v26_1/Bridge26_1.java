package dev.skyhorizons.nms.v26_1;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.nms.EntityPacketHelper;
import dev.skyhorizons.nms.NmsBridge;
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
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.phys.Vec3;

import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;

/** Native MC 26.1–26.2 NMS bridge: 100% direct typed calls, zero reflection. */
public final class Bridge26_1 extends NmsBridge {
    @Override
    public boolean runNoiseAndSurface(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, WorldGenerationContext genContext,
        RandomState randomState, BiomeManager baseBiomeManager, Registry<Biome> biomeRegistry,
        ProtoChunk proto, StructureManager sm, int cx, int cz, Set<Holder<Biome>> possibleBiomes
    ) {
        noiseGenerator.fillFromNoise(Blender.empty(), randomState, sm, proto).join();
        if (SurfaceRulePruner26_1.isUsable() && possibleBiomes != null && !possibleBiomes.isEmpty()) {
            NoiseChunk nc = proto.getOrCreateNoiseChunk(c -> null);
            if (nc != null) {
                NoiseGeneratorSettings genSettings = noiseGenerator.generatorSettings().value();
                SurfaceRules.RuleSource pruned = SurfaceRulePruner26_1.prune(genSettings.surfaceRule(), possibleBiomes);
                if (pruned != null) {
                    randomState.surfaceSystem().buildSurface(
                        randomState, baseBiomeManager.withDifferentSource(proto), biomeRegistry,
                        genSettings.useLegacyRandomSource(), genContext, proto, nc, pruned
                    );
                }
                return true;
            }
        }
        noiseGenerator.buildSurface(
            proto, genContext, randomState, sm,
            baseBiomeManager.withDifferentSource(proto), biomeRegistry, Blender.empty()
        );
        return true;
    }

    @Override
    public Climate.Sampler resolveSampler(RandomState randomState) { return randomState.sampler(); }

    @Override
    public QuartBiomeLookup resolveNoiseBiomeSource(BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler) {
        return sampler == null ? null : (qx, qy, qz) -> biomeSource.getNoiseBiome(qx, qy, qz, sampler);
    }

    @Override
    public BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk) { return base.withDifferentSource(chunk); }

    @Override
    public IntBinaryOperator resolveSurfaceEstimator(RandomState randomState) {
        if (randomState == null) return null;
        DensityFunction prelim = randomState.router().preliminarySurfaceLevel();
        return prelim == null ? null : (bx, bz) -> (int) Math.floor(prelim.compute(new DensityFunction.SinglePointContext(bx, 0, bz)));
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
        return holder.value().generate(
            holder, (ResourceKey<Level>) dimension, registries, generator,
            biomeSource, randomState, templates, seed, pos, 0, height, biomePred
        );
    }

    @Override
    public boolean placeFeature(PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return feature.placeWithBiomeCheck(level, generator, random, origin);
    }

    @Override
    public boolean placeRawFeature(PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin) {
        return feature.feature().value().place(level, generator, random, origin);
    }

    @Override
    public StructureTemplateManager resolveTemplateManager(ServerLevel level) { return level.getStructureManager(); }

    @Override
    public Object unwrapFeature(Object elem) {
        if (elem instanceof Holder<?> h) elem = h.value();
        return elem instanceof ConfiguredFeature<?, ?> cf ? cf.feature() : elem;
    }

    @Override
    public long chunkKey(ClientboundLevelChunkWithLightPacket packet) { return ChunkKeys.pack(packet.getX(), packet.getZ()); }

    @Override
    public ClientboundLoginPacket withRadius(ClientboundLoginPacket l, int radius) {
        return new ClientboundLoginPacket(
            l.playerId(), l.hardcore(), l.levels(), l.maxPlayers(), radius, l.simulationDistance(),
            l.reducedDebugInfo(), l.showDeathScreen(), l.doLimitedCrafting(), l.commonPlayerSpawnInfo(), l.enforcesSecureChat()
        );
    }

    @Override
    public void writeLight(
        RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
        List<byte[]> skyLayers, List<byte[]> blockLayers
    ) {
        out.writeBitSet(sky);
        out.writeBitSet(block);
        out.writeBitSet(darkSky);
        out.writeBitSet(darkBlock);
        out.writeVarInt(skyLayers.size());
        for (byte[] layer : skyLayers) out.writeByteArray(layer);
        out.writeVarInt(blockLayers.size());
        for (byte[] layer : blockLayers) out.writeByteArray(layer);
    }

    @Override
    public Vec3 vehiclePosition(ServerboundMoveVehiclePacket packet) { return packet.position(); }

    @Override
    public Object[] fastPalette(PalettedContainer.Data<?> data) { return data == null ? null : data.moonrise$getPalette(); }

    @Override public Class<?> inboundSwingClass() { return ServerboundSwingPacket.class; }
    @Override public Class<?> outboundSwingClass() { return ClientboundAnimatePacket.class; }
    @Override public int nextEntityId(ServerLevel level) { return Entity.nextEntityId(); }
    @Override public IntList removeEntityIds(ClientboundRemoveEntitiesPacket packet) { return packet.getEntityIds(); }
    @Override public boolean isPlayer(ClientboundAddEntityPacket packet) { return packet.getType() == EntityType.PLAYER; }

    @Override
    public ClientboundAddEntityPacket addEntity(int replicaId, UUID uuid, double x, double y, double z, float pitch, float yaw, float headYaw) {
        return new ClientboundAddEntityPacket(replicaId, uuid, x, y, z, pitch, yaw, EntityType.PLAYER, 0, Vec3.ZERO, headYaw);
    }

    @Override
    public ClientboundEntityPositionSyncPacket positionSync(int replicaId, double x, double y, double z, float yaw, float pitch, float headYaw, boolean onGround) {
        return new ClientboundEntityPositionSyncPacket(replicaId, new PositionMoveRotation(new Vec3(x, y, z), Vec3.ZERO, yaw, pitch), onGround);
    }

    @Override
    public Packet<?> tryRelativeMove(int replicaId, VecDeltaCodec codec, Vec3 targetPos, boolean rotChanged, byte yawByte, byte pitchByte, boolean onGround) {
        long qx = codec.encodeX(targetPos), qy = codec.encodeY(targetPos), qz = codec.encodeZ(targetPos);
        if (qx < Short.MIN_VALUE || qx > Short.MAX_VALUE || qy < Short.MIN_VALUE || qy > Short.MAX_VALUE || qz < Short.MIN_VALUE || qz > Short.MAX_VALUE) {
            return null;
        }
        codec.setBase(codec.decode(qx, qy, qz));
        return rotChanged
            ? new ClientboundMoveEntityPacket.PosRot(replicaId, (short) qx, (short) qy, (short) qz, yawByte, pitchByte, onGround)
            : new ClientboundMoveEntityPacket.Pos(replicaId, (short) qx, (short) qy, (short) qz, onGround);
    }

    @Override
    public int inboundSwingHand(Object msg) {
        return msg instanceof ServerboundSwingPacket swing ? (swing.getHand() == InteractionHand.OFF_HAND ? 1 : 0) : -1;
    }

    @Override
    public int outboundSelfSwingHand(Object msg, int selfEntityId) {
        if (selfEntityId < 0 || !(msg instanceof ClientboundAnimatePacket anim) || anim.getId() != selfEntityId) return -1;
        return anim.getAction() == 0 ? 0 : (anim.getAction() == 3 ? 1 : -1);
    }

    @Override
    public Packet<? super ClientGamePacketListener> swingPacket(int replicaId, boolean offHand) {
        return EntityPacketHelper.decodeAnimateSwing(replicaId, offHand);
    }
}
