package dev.skyhorizons.chunk;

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
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.ticks.BlackholeTickAccess;
import net.minecraft.world.ticks.LevelTickAccess;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.function.Predicate;

/**
 * Zero-reflection single-chunk {@link WorldGenLevel} view over an in-memory tight-band
 * {@link ProtoChunk}, with lazy on-demand top air sections above {@code proto.getMaxY()}
 * and cross-chunk spillover capture (1..4 blocks into cardinal neighbors) for seamless tree
 * canopies and roof eaves across chunk boundaries.
 */
final class SingleChunkWorldGenLevel implements WorldGenLevel {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final FluidState EMPTY_FLUID = Fluids.EMPTY.defaultFluidState();
    private static final int SPILL_MARGIN = 4;

    private final ServerLevel level;
    private final ProtoChunk proto;
    private final LevelChunkSection[] sections;
    private final PalettedContainerFactory containerFactory;
    private final BiomeManager biomeManager;
    private final BlockState belowBandFiller;
    private final @Nullable ChunkBorderIndex borderIndex;
    private final int cx;
    private final int cz;
    private final int minX;
    private final int maxX;
    private final int minZ;
    private final int maxZ;
    private final int bandMinY;
    private final int bandMaxY;
    private final int bandMinSectionY;
    private final int worldMaxY;
    private final int extraTopStartSec;
    private final int extraTopCount;
    private final int seaLevel;
    private final long seed;

    private LevelChunkSection[] extraTopSections;
    private int highestExtraIdx = -1;

    SingleChunkWorldGenLevel(
        ServerLevel level,
        ProtoChunk proto,
        int cx, int cz,
        int seaLevel,
        BlockState belowBandFiller,
        @Nullable ChunkBorderIndex borderIndex
    ) {
        this.level = level;
        this.proto = proto;
        this.sections = proto.getSections();
        this.containerFactory = level.palettedContainerFactory();
        this.biomeManager = SurfaceSynthesizer.biomeManagerForChunk(level.getBiomeManager(), proto);
        this.belowBandFiller = belowBandFiller;
        this.borderIndex = borderIndex;
        this.cx = cx;
        this.cz = cz;
        this.minX = cx << 4;
        this.maxX = this.minX + 15;
        this.minZ = cz << 4;
        this.maxZ = this.minZ + 15;
        this.bandMinY = proto.getMinY();
        this.bandMaxY = proto.getMaxY();
        this.bandMinSectionY = proto.getMinSectionY();
        this.worldMaxY = level.getMinY() + level.getHeight() - 1;
        this.extraTopStartSec = (this.bandMaxY + 1) >> 4;
        this.extraTopCount = Math.max(0, (this.worldMaxY >> 4) - this.extraTopStartSec + 1);
        this.seaLevel = seaLevel;
        this.seed = level.getSeed();
    }

    @Nullable
    LevelChunkSection[] extraTopSections() {
        return extraTopSections;
    }

    int extraTopStartSectionY() {
        return extraTopStartSec;
    }

    int highestExtraIndex() {
        return highestExtraIdx;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        int y = pos.getY();
        if (y < bandMinY) return belowBandFiller;
        if (y > worldMaxY) return AIR;
        int x = pos.getX();
        int z = pos.getZ();
        if (x < minX || x > maxX || z < minZ || z > maxZ) return AIR;
        if (y <= bandMaxY) {
            LevelChunkSection sec = sections[(y >> 4) - bandMinSectionY];
            return sec == null || sec.hasOnlyAir() ? AIR : sec.getBlockState(x & 15, y & 15, z & 15);
        }
        if (extraTopSections == null) return AIR;
        int idx = (y >> 4) - extraTopStartSec;
        if (idx < 0 || idx > highestExtraIdx) return AIR;
        LevelChunkSection sec = extraTopSections[idx];
        return sec == null || sec.hasOnlyAir() ? AIR : sec.getBlockState(x & 15, y & 15, z & 15);
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        int y = pos.getY();
        if (y < bandMinY || y > worldMaxY) return EMPTY_FLUID;
        int x = pos.getX();
        int z = pos.getZ();
        if (x < minX || x > maxX || z < minZ || z > maxZ) return EMPTY_FLUID;
        if (y <= bandMaxY) {
            LevelChunkSection sec = sections[(y >> 4) - bandMinSectionY];
            return sec == null || sec.hasOnlyAir() ? EMPTY_FLUID : sec.getFluidState(x & 15, y & 15, z & 15);
        }
        if (extraTopSections == null) return EMPTY_FLUID;
        int idx = (y >> 4) - extraTopStartSec;
        if (idx < 0 || idx > highestExtraIdx) return EMPTY_FLUID;
        LevelChunkSection sec = extraTopSections[idx];
        return sec == null || sec.hasOnlyAir() ? EMPTY_FLUID : sec.getFluidState(x & 15, y & 15, z & 15);
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean setBlock(BlockPos pos, BlockState state, int flags, int maxUpdateDepth) {
        int x = pos.getX();
        int y = pos.getY();
        int z = pos.getZ();
        if (y < bandMinY || y > worldMaxY) {
            return false;
        }
        if (x < minX || x > maxX || z < minZ || z > maxZ) {
            // Capture 1..4 block canopy / eaves spillover into adjacent chunks instead of slicing trees in half.
            if (borderIndex != null && !state.isAir()
                && x >= minX - SPILL_MARGIN && x <= maxX + SPILL_MARGIN
                && z >= minZ - SPILL_MARGIN && z <= maxZ + SPILL_MARGIN) {
                borderIndex.recordSpillover(x >> 4, z >> 4, x & 15, y, z & 15, state);
            }
            return false;
        }
        if (y <= bandMaxY) {
            proto.setBlockState(pos, state);
            return true;
        }
        int idx = (y >> 4) - extraTopStartSec;
        if (idx < 0 || idx >= extraTopCount) return false;
        if (extraTopSections == null) {
            if (state.isAir()) return true;
            extraTopSections = new LevelChunkSection[extraTopCount];
        }
        LevelChunkSection sec = extraTopSections[idx];
        if (sec == null) {
            if (state.isAir()) return true;
            PalettedContainer<Holder<Biome>> biomes =
                (PalettedContainer<Holder<Biome>>) sections[sections.length - 1].getBiomes();
            sec = new LevelChunkSection(containerFactory.createForBlockStates(), biomes);
            extraTopSections[idx] = sec;
            if (idx > highestExtraIdx) highestExtraIdx = idx;
        }
        sec.setBlockState(x & 15, y & 15, z & 15, state, false);
        return true;
    }

    @Override
    public boolean removeBlock(BlockPos pos, boolean isMoving) {
        return setBlock(pos, AIR, 3, 0);
    }

    @Override
    public boolean destroyBlock(BlockPos pos, boolean dropBlock, @Nullable Entity entity, int recursionLeft) {
        return setBlock(pos, AIR, 3, 0);
    }

    @Override
    public boolean ensureCanWrite(BlockPos pos) {
        int x = pos.getX();
        int z = pos.getZ();
        return x >= minX - SPILL_MARGIN && x <= maxX + SPILL_MARGIN
            && z >= minZ - SPILL_MARGIN && z <= maxZ + SPILL_MARGIN;
    }

    @Override
    public int getHeight(Heightmap.Types heightmapType, int x, int z) {
        if (x >= minX && x <= maxX && z >= minZ && z <= maxZ) {
            int lx = x & 15;
            int lz = z & 15;
            if (extraTopSections != null) {
                var pred = heightmapType.isOpaque();
                for (int idx = highestExtraIdx; idx >= 0; idx--) {
                    LevelChunkSection sec = extraTopSections[idx];
                    if (sec == null || sec.hasOnlyAir()) continue;
                    int secBaseY = (extraTopStartSec + idx) << 4;
                    for (int ly = 15; ly >= 0; ly--) {
                        if (pred.test(sec.getBlockState(lx, ly, lz))) {
                            return secBaseY + ly + 1;
                        }
                    }
                }
            }
            return proto.getHeight(heightmapType, lx, lz) + 1;
        }
        return seaLevel;
    }

    @Override
    public boolean isOutsideBuildHeight(int y) {
        return y < bandMinY || y > worldMaxY;
    }

    @Override
    public boolean isOutsideBuildHeight(BlockPos pos) {
        int y = pos.getY();
        return y < bandMinY || y > worldMaxY;
    }

    @Override
    public Holder<Biome> getBiome(BlockPos pos) {
        int lx = Math.max(0, Math.min(15, pos.getX() - minX));
        int lz = Math.max(0, Math.min(15, pos.getZ() - minZ));
        int cy = Math.max(bandMinY, Math.min(bandMaxY, pos.getY()));
        return proto.getNoiseBiome(lx >> 2, (cy - bandMinY) >> 2, lz >> 2);
    }

    @Override
    public Holder<Biome> getUncachedNoiseBiome(int qx, int qy, int qz) {
        int lx = Math.max(0, Math.min(3, qx - (cx << 2)));
        int lz = Math.max(0, Math.min(3, qz - (cz << 2)));
        int ly = Math.max(0, Math.min((bandMaxY - bandMinY) >> 2, qy - (bandMinY >> 2)));
        return proto.getNoiseBiome(lx, ly, lz);
    }

    @Override
    public BiomeManager getBiomeManager() {
        return biomeManager;
    }

    @Override
    public boolean isStateAtPosition(BlockPos pos, Predicate<BlockState> state) {
        return state.test(getBlockState(pos));
    }

    @Override
    public boolean isFluidAtPosition(BlockPos pos, Predicate<FluidState> predicate) {
        return predicate.test(getFluidState(pos));
    }

    @Override
    public @Nullable ChunkAccess getChunk(int x, int z, ChunkStatus requiredStatus, boolean nonnull) {
        return (x == cx && z == cz) ? proto : null;
    }

    @Override
    public boolean hasChunk(int chunkX, int chunkZ) {
        return chunkX == cx && chunkZ == cz;
    }

    @Override public long getSeed() { return seed; }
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
    @Override public int getMinY() { return level.getMinY(); }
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
