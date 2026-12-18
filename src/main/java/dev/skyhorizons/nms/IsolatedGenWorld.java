package dev.skyhorizons.nms;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.DifficultyInstance;
import net.minecraft.world.attribute.EnvironmentAttributeReader;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Isolated single-chunk {@link WorldGenLevel} sandbox in L1 {@code nms}.
 * Reusable via {@link #bind} / {@link #unbind} to avoid per-chunk allocations.
 * Uses a functional {@link SpilloverSink} callback so {@code nms} has zero dependency on {@code synth}.
 */
public final class IsolatedGenWorld implements WorldGenLevel {
    private static final int MAX_SPILL_BLOCKS = 4;

    @FunctionalInterface
    public interface SpilloverSink {
        void accept(int targetChunkX, int targetChunkZ, int localX, int worldY, int localZ, BlockState state);
    }

    private ServerLevel level;
    private ProtoChunk proto;
    private BiomeManager biomeManager;
    private int cx;
    private int cz;
    private int baseX;
    private int baseZ;
    private int seaLevel;
    private int bandMinY;
    private int bandMaxYExclusive;
    private int worldMinY;
    private int worldMaxYExclusive;
    private int extraStartSecY;
    private BlockState belowBandFiller;
    private @Nullable SpilloverSink spilloverSink;

    private LevelChunkSection[] extraTopSections;
    private int highestExtraIndex = -1;

    public IsolatedGenWorld() {}

    public IsolatedGenWorld(
        ServerLevel level,
        ProtoChunk proto,
        int cx,
        int cz,
        int seaLevel,
        BlockState belowBandFiller,
        @Nullable SpilloverSink spilloverSink
    ) {
        bind(level, proto, cx, cz, seaLevel, belowBandFiller, spilloverSink);
    }

    public void bind(
        ServerLevel level,
        ProtoChunk proto,
        int cx,
        int cz,
        int seaLevel,
        BlockState belowBandFiller,
        @Nullable SpilloverSink spilloverSink
    ) {
        this.level = level;
        this.proto = proto;
        this.biomeManager = NmsBridge.INSTANCE.biomeManagerForChunk(level.getBiomeManager(), proto);
        this.cx = cx;
        this.cz = cz;
        this.baseX = cx << 4;
        this.baseZ = cz << 4;
        this.seaLevel = seaLevel;
        this.bandMinY = proto.getMinY();
        this.bandMaxYExclusive = this.bandMinY + proto.getHeight();
        this.worldMinY = level.getMinY();
        this.worldMaxYExclusive = this.worldMinY + level.getHeight();
        this.extraStartSecY = this.bandMaxYExclusive >> 4;
        this.belowBandFiller = belowBandFiller != null ? belowBandFiller : Blocks.STONE.defaultBlockState();
        this.spilloverSink = spilloverSink;
        this.extraTopSections = null;
        this.highestExtraIndex = -1;
    }

    /** Clears strong references so pooled instances never retain ProtoChunks or World references. */
    public void unbind() {
        this.level = null;
        this.proto = null;
        this.biomeManager = null;
        this.belowBandFiller = null;
        this.spilloverSink = null;
        this.extraTopSections = null;
        this.highestExtraIndex = -1;
    }

    public LevelChunkSection[] extraTopSections() { return extraTopSections; }
    public int extraTopStartSectionY() { return extraStartSecY; }
    public int highestExtraIndex() { return highestExtraIndex; }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        if ((x >> 4) == cx && (z >> 4) == cz) {
            if (y >= bandMinY && y < bandMaxYExclusive) return proto.getBlockState(x, y, z);
            if (y >= bandMaxYExclusive && y < worldMaxYExclusive && extraTopSections != null) {
                int idx = (y >> 4) - extraStartSecY;
                if (idx >= 0 && idx < extraTopSections.length && extraTopSections[idx] != null) {
                    return extraTopSections[idx].getBlockState(x & 15, y & 15, z & 15);
                }
            }
        }
        if (y < bandMinY && y >= worldMinY) return belowBandFiller;
        return Blocks.AIR.defaultBlockState();
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return getBlockState(pos).getFluidState();
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int maxUpdateDepth) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        if (y < worldMinY || y >= worldMaxYExclusive) return false;
        int tx = x >> 4;
        int tz = z >> 4;
        if (tx != cx || tz != cz) {
            if (spilloverSink != null && !state.isAir()
                && x >= baseX - MAX_SPILL_BLOCKS && x < baseX + 16 + MAX_SPILL_BLOCKS
                && z >= baseZ - MAX_SPILL_BLOCKS && z < baseZ + 16 + MAX_SPILL_BLOCKS) {
                spilloverSink.accept(tx, tz, x & 15, y, z & 15, state);
            }
            return false;
        }
        if (y < bandMinY) return false;
        if (y < bandMaxYExclusive) {
            proto.setBlockState(pos, state, flags);
            return true;
        }
        if (state.isAir() && extraTopSections == null) return false;
        int idx = (y >> 4) - extraStartSecY;
        int maxExtra = ((worldMaxYExclusive - 1) >> 4) - extraStartSecY + 1;
        if (idx < 0 || idx >= maxExtra) return false;
        if (extraTopSections == null) extraTopSections = new LevelChunkSection[maxExtra];
        LevelChunkSection sec = extraTopSections[idx];
        if (sec == null) {
            if (state.isAir()) return false;
            LevelChunkSection topBand = proto.getSections()[proto.getSections().length - 1];
            PalettedContainer<Holder<Biome>> sharedBiomes = (PalettedContainer<Holder<Biome>>) topBand.getBiomes();
            sec = new LevelChunkSection(level.palettedContainerFactory().createForBlockStates(), sharedBiomes);
            extraTopSections[idx] = sec;
        }
        sec.setBlockState(x & 15, y & 15, z & 15, state, false);
        if (idx > highestExtraIndex) highestExtraIndex = idx;
        return true;
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean isMoving) {
        return setBlock(pos, Blocks.AIR.defaultBlockState(), 3, 0);
    }

    @Override
    public boolean destroyBlock(BlockPos pos, boolean dropBlock, @Nullable Entity entity, int recursionLeft) {
        return setBlock(pos, Blocks.AIR.defaultBlockState(), 3, 0);
    }

    @Override
    public boolean ensureCanWrite(BlockPos pos) {
        int x = pos.getX(), z = pos.getZ();
        return x >= baseX - MAX_SPILL_BLOCKS && x < baseX + 16 + MAX_SPILL_BLOCKS
            && z >= baseZ - MAX_SPILL_BLOCKS && z < baseZ + 16 + MAX_SPILL_BLOCKS
            && pos.getY() >= worldMinY && pos.getY() < worldMaxYExclusive;
    }

    @Override
    public int getHeight(Heightmap.Types heightmapType, int x, int z) {
        if ((x >> 4) != cx || (z >> 4) != cz) return seaLevel;
        int lx = x & 15, lz = z & 15;
        if (extraTopSections != null && highestExtraIndex >= 0) {
            var pred = heightmapType.isOpaque();
            for (int idx = highestExtraIndex; idx >= 0; idx--) {
                LevelChunkSection sec = extraTopSections[idx];
                if (sec == null || sec.hasOnlyAir()) continue;
                int secBaseY = (extraStartSecY + idx) << 4;
                for (int ly = 15; ly >= 0; ly--) {
                    if (pred.test(sec.getBlockState(lx, ly, lz))) return secBaseY + ly + 1;
                }
            }
        }
        // Alias redundant *_WG heightmaps to their identical live predicates (NOT_AIR / MATERIAL_MOTION_BLOCKING)
        Heightmap.Types effective = heightmapType == Heightmap.Types.WORLD_SURFACE_WG ? Heightmap.Types.WORLD_SURFACE
            : (heightmapType == Heightmap.Types.OCEAN_FLOOR_WG ? Heightmap.Types.OCEAN_FLOOR : heightmapType);
        return proto.getHeight(effective, lx, lz) + 1;
    }

    @Override public boolean isOutsideBuildHeight(int y) { return y < worldMinY || y >= worldMaxYExclusive; }
    @Override public boolean isOutsideBuildHeight(BlockPos pos) { return isOutsideBuildHeight(pos.getY()); }

    @Override
    public Holder<Biome> getBiome(BlockPos pos) {
        int lx = Math.max(0, Math.min(15, pos.getX() - baseX));
        int lz = Math.max(0, Math.min(15, pos.getZ() - baseZ));
        int ly = Math.max(bandMinY, Math.min(bandMaxYExclusive - 1, pos.getY()));
        return proto.getNoiseBiome(lx >> 2, ly >> 2, lz >> 2);
    }

    @Override
    public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
        int minQy = bandMinY >> 2;
        int maxQy = (bandMaxYExclusive - 1) >> 2;
        int cy = Math.clamp(qy, minQy, maxQy);
        return proto.getNoiseBiome(Math.clamp(qx - (cx << 2), 0, 3), cy, Math.clamp(qz - (cz << 2), 0, 3));
    }

    @Override public BiomeManager getBiomeManager() { return biomeManager; }
    @Override public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> state) { return state.test(getBlockState(pos)); }
    @Override public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> predicate) { return predicate.test(getFluidState(pos)); }
    @Override public @Nullable ChunkAccess getChunk(int x, int z, ChunkStatus requiredStatus, boolean nonnull) { return (x == cx && z == cz) ? proto : null; }
    @Override public boolean hasChunk(int chunkX, int chunkZ) { return chunkX == cx && chunkZ == cz; }
    @Override public long getSeed() { return level.getSeed(); }
    @Override public ServerLevel getLevel() { return level; }
    @Override public ServerLevel getMinecraftWorld() { return level; }
    @Override public @Nullable ChunkAccess getChunkIfLoadedImmediately(int chunkX, int chunkZ) { return (chunkX == cx && chunkZ == cz) ? proto : null; }
    @Override public BlockState getBlockStateIfLoaded(BlockPos pos) { return getBlockState(pos); }
    @Override public FluidState getFluidIfLoaded(BlockPos pos) { return getFluidState(pos); }
    @Override public @Nullable MinecraftServer getServer() { return level.getServer(); }
    @Override public RegistryAccess registryAccess() { return level.registryAccess(); }
    @Override public FeatureFlagSet enabledFeatures() { return level.enabledFeatures(); }
    @Override public DimensionType dimensionType() { return level.dimensionType(); }
    @Override public LevelData getLevelData() { return level.getLevelData(); }
    @Override public DifficultyInstance getCurrentDifficultyAt(BlockPos pos) { return level.getCurrentDifficultyAt(pos); }
    @Override public RandomSource getRandom() { return level.getRandom(); }
    @Override public int getSeaLevel() { return seaLevel; }
    @Override public int getMinY() { return worldMinY; }
    @Override public int getHeight() { return level.getHeight(); }
    @Override public boolean isClientSide() { return false; }
    @Override public int getSkyDarken() { return 0; }
    @Override public WorldBorder getWorldBorder() { return level.getWorldBorder(); }
    @Override public ChunkSource getChunkSource() { return level.getChunkSource(); }
    @Override public LevelLightEngine getLightEngine() { return level.getLightEngine(); }
    @Override public LevelTickAccess<Block> getBlockTicks() { return BlackholeTickAccess.emptyLevelList(); }
    @Override public LevelTickAccess<Fluid> getFluidTicks() { return BlackholeTickAccess.emptyLevelList(); }
    @Override public long nextSubTickCount() { return 0L; }
    @Override public EnvironmentAttributeReader environmentAttributes() { return level.environmentAttributes(); }
    public float getShade(Direction direction, boolean shade) { return 1.0f; }
    @Override public @Nullable BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public boolean addFreshEntity(Entity entity) { return false; }
    @Override public List<Entity> getEntities(@Nullable Entity entity, AABB area, Predicate<? super Entity> predicate) { return List.of(); }
    @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> entityTypeTest, AABB bounds, Predicate<? super T> predicate) { return List.of(); }
    @Override public List<? extends Player> players() { return List.of(); }
    @Override public void playSound(@Nullable Entity source, BlockPos pos, SoundEvent sound, SoundSource category, float volume, float pitch) {}
    @Override public void addParticle(ParticleOptions parameters, double x, double y, double z, double xSpeed, double ySpeed, double zSpeed) {}
    @Override public void levelEvent(@Nullable Entity source, int type, BlockPos pos, int data) {}
    @Override public void gameEvent(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context) {}
    @Override public List<net.minecraft.world.phys.shapes.VoxelShape> getEntityCollisions(@Nullable Entity entity, AABB collisionBox) { return List.of(); }
}
