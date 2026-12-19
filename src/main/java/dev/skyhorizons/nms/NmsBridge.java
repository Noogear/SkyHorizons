package dev.skyhorizons.nms;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.common.PlatformHooks;
import ca.spottedleaf.moonrise.patches.chunk_system.io.ChunkSystemRegionFileStorage;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import ca.spottedleaf.moonrise.patches.starlight.blockstate.StarlightAbstractBlockState;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import io.netty.channel.Channel;
import io.papermc.paper.configuration.GlobalConfiguration;
import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.RegionFile;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.block.CraftBiome;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.craftbukkit.generator.CraftChunkData;
import org.bukkit.craftbukkit.generator.CustomChunkGenerator;
import org.bukkit.craftbukkit.util.RandomSourceWrapper;
import org.bukkit.entity.Player;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.WorldInfo;
import org.spigotmc.SpigotConfig;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.Deflater;

import static java.lang.invoke.MethodType.methodType;

/**
 * Unified per-version NMS bridge: exactly one concrete subclass ({@code v26_1} or {@code v26_3})
 * is loaded per JVM run, enabling HotSpot C2 CHA monomorphic inlining with zero runtime dispatch cost.
 */
public abstract class NmsBridge {
    public static final NmsBridge INSTANCE = load();
    public static final Class<?> INBOUND_SWING_CLASS = INSTANCE.inboundSwingClass();
    public static final Class<?> OUTBOUND_SWING_CLASS = INSTANCE.outboundSwingClass();

    private static final VarHandle CHUNK_UNSAVED = ReflectionKit.findPrivateField(
        ChunkAccess.class, boolean.class, "unsaved", "isUnsaved");
    @SuppressWarnings("rawtypes")
    private static final VarHandle CONTAINER_STRATEGY = ReflectionKit.findPrivateField(
        PalettedContainer.class, Strategy.class, "strategy");
    private static final VarHandle REGION_OFFSETS = ReflectionKit.findPrivateField(
        RegionFile.class, IntBuffer.class, "offsets");

    private static final Class<?>[] MACRO_DIRECT_CLASSES = resolveFeatureClasses(
        "TreeFeature", "FallenTreeFeature", "HugeFungusFeature", "AbstractHugeMushroomFeature",
        "BambooFeature", "ChorusPlantFeature", "IcebergFeature", "EndIslandFeature",
        "EndSpikeFeature", "EndGatewayFeature", "SpikeFeature", "DeltaFeature",
        "BlockBlobFeature", "BlueIceFeature", "SnowAndFreezeFeature", "LargeDripstoneFeature",
        "SteppedColumnClusterFeature", "BasaltColumnsFeature",
        "SingleBlockPillarFeature", "BasaltPillarFeature"
    );
    private static final Class<?>[] MACRO_VEG_PATCH_CLASSES = resolveFeatureClasses(
        "BlockColumnFeature", "ProjectedRandomPatchySquare", "RandomPatchFeature"
    );
    private static final Class<?>[] MACRO_GLOWSTONE_CLASSES = resolveFeatureClasses(
        "RandomNeighborSpreadFeature", "GlowstoneFeature"
    );
    private static final Class<?>[] STAMP_BAKABLE_DIRECT = resolveFeatureClasses(
        "TreeFeature", "FallenTreeFeature", "HugeFungusFeature", "AbstractHugeMushroomFeature",
        "BambooFeature", "ChorusPlantFeature", "SpikeFeature"
    );
    private static final Class<?>[] SNOW_FREEZE_CLASSES = resolveFeatureClasses(
        "SnowAndFreezeFeature"
    );

    @FunctionalInterface
    public interface QuartBiomeLookup {
        Holder<Biome> getNoiseBiome(int qx, int qy, int qz);
    }

    @FunctionalInterface
    public interface RegionStorageProbe {
        /**
         * Zero-IO memory probe against Moonrise's loaded region cache.
         * Returns {@code +1} if present, {@code -1} if absent, or {@code 0} if region is not loaded.
         */
        int probe(int cx, int cz);
    }

    private static NmsBridge load() {
        String impl = ReflectionKit.findClass("net.minecraft.world.level.levelgen.material.rule.MaterialRule") != null
            ? "dev.skyhorizons.nms.v26_3.Bridge26_3"
            : "dev.skyhorizons.nms.v26_1.Bridge26_1";
        try {
            return (NmsBridge) Class.forName(impl, true, NmsBridge.class.getClassLoader())
                .getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            throw new ExceptionInInitializerError(new IllegalStateException("Failed to load " + impl, t));
        }
    }

    // ==================== Version-Specific WorldGen ====================

    public abstract boolean runNoiseAndSurface(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, WorldGenerationContext genContext,
        RandomState randomState, BiomeManager baseBiomeManager, Registry<Biome> biomeRegistry,
        ProtoChunk proto, StructureManager sm, int cx, int cz, Set<Holder<Biome>> possibleBiomes
    );

    /**
     * Runs only vanilla surface/material rules over a {@link ProtoChunk} whose base stone/fluid blocks
     * and {@code WORLD_SURFACE_WG} heightmap were already rasterized from a cached Macro-Tile (MC 26.3+).
     */
    public boolean runSurfaceOnly(
        ServerLevel level, NoiseBasedChunkGenerator noiseGenerator, RandomState randomState,
        BiomeManager baseBiomeManager, ProtoChunk proto, StructureManager sm,
        int cx, int cz, Set<Holder<Biome>> possibleBiomes
    ) {
        return false;
    }

    public abstract Climate.Sampler resolveSampler(RandomState randomState);

    public abstract QuartBiomeLookup resolveNoiseBiomeSource(
        BiomeSource biomeSource, RandomState randomState, Climate.Sampler sampler
    );

    public abstract BiomeManager biomeManagerForChunk(BiomeManager base, ChunkAccess chunk);

    public abstract IntBinaryOperator resolveSurfaceEstimator(RandomState randomState);

    public MacroDensitySampler createMacroDensitySampler(
        ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState, boolean hasCeiling
    ) {
        return null;
    }

    public FlatSurfaceEngine createFlatSurfaceEngine(
        ServerLevel level, NoiseBasedChunkGenerator generator, RandomState randomState,
        int minY, int seaLevel, BlockState defaultBlock
    ) {
        return null;
    }

    public abstract boolean isStructureChunk(StructurePlacement placement, ChunkGeneratorStructureState state, int cx, int cz);

    public abstract StructureStart generateStructure(
        Holder<Structure> holder, ResourceKey<?> dimension, RegistryAccess registries, ChunkGenerator generator,
        BiomeSource biomeSource, Climate.Sampler climateSampler, RandomState randomState,
        StructureTemplateManager templates, long seed, ChunkPos pos, LevelHeightAccessor height,
        Predicate<Holder<Biome>> biomePred
    );

    public abstract boolean placeFeature(
        PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin
    );

    public abstract boolean placeRawFeature(
        PlacedFeature feature, WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin
    );

    /** Evaluates per-chunk attempt count for a PlacedFeature's repeating/rarity modifiers (MC 26.3+). */
    public int evaluateFeatureAttempts(PlacedFeature feature, RandomSource random, BlockPos origin) {
        return 0;
    }

    /** Returns {@code SurfaceWaterDepthFilter.maxWaterDepth()} if present, or {@code 0} (dry land only). */
    public int featureMaxWaterDepth(PlacedFeature feature) {
        return 0;
    }

    public abstract StructureTemplateManager resolveTemplateManager(ServerLevel level);

    public abstract Object unwrapFeature(Object elem);

    // ==================== Version-Specific Transport & WorldAccess ====================

    public abstract long chunkKey(ClientboundLevelChunkWithLightPacket packet);

    public abstract ClientboundLoginPacket withRadius(ClientboundLoginPacket login, int radius);

    public abstract void writeLight(
        RegistryFriendlyByteBuf out, BitSet sky, BitSet block, BitSet darkSky, BitSet darkBlock,
        List<byte[]> skyLayers, List<byte[]> blockLayers
    );

    public abstract Vec3 vehiclePosition(ServerboundMoveVehiclePacket packet);

    public abstract Object[] fastPalette(PalettedContainer.Data<?> data);

    public BlockState fastPaletteValue(Palette<BlockState> palette, Object[] fastArr, int slot) {
        if (fastArr != null && slot < fastArr.length) {
            Object v = fastArr[slot];
            if (v != null) return (BlockState) v;
        }
        return palette.valueFor(slot);
    }

    public BlockEntity loadBlockEntity(BlockPos pos, BlockState state, CompoundTag tag, RegistryAccess registries) {
        return BlockEntity.loadStatic(pos, state, tag, registries);
    }

    public CompoundTag blockEntityUpdateTag(BlockEntity entity, RegistryAccess registries) {
        return entity.getUpdateTag(registries);
    }

    // ==================== Version-Specific Entity Packets ====================

    public abstract Class<?> inboundSwingClass();

    public abstract Class<?> outboundSwingClass();

    public abstract int nextEntityId(ServerLevel level);

    public abstract IntList removeEntityIds(ClientboundRemoveEntitiesPacket packet);

    public abstract boolean isPlayer(ClientboundAddEntityPacket packet);

    public abstract ClientboundAddEntityPacket addEntity(
        int replicaId, UUID uuid, double x, double y, double z, float pitch, float yaw, float headYaw
    );

    public abstract ClientboundEntityPositionSyncPacket positionSync(
        int replicaId, double x, double y, double z, float yaw, float pitch, float headYaw, boolean onGround
    );

    public abstract Packet<?> tryRelativeMove(
        int replicaId, VecDeltaCodec codec, Vec3 targetPos,
        boolean rotChanged, byte yawByte, byte pitchByte, boolean onGround
    );

    public abstract int inboundSwingHand(Object msg);

    public abstract int outboundSelfSwingHand(Object msg, int selfEntityId);

    public abstract Packet<? super ClientGamePacketListener> swingPacket(int replicaId, boolean offHand);

    // ==================== Overridable Platform & Factory Hooks ====================

    public int paperCompressionLevel() {
        try {
            var global = GlobalConfiguration.get();
            if (global != null && global.misc != null && global.misc.compressionLevel != null) {
                int level = global.misc.compressionLevel.value().orElse(Deflater.DEFAULT_COMPRESSION);
                if (level >= -1 && level <= 9) return level;
            }
        } catch (RuntimeException | LinkageError ignored) {}
        return Deflater.DEFAULT_COMPRESSION;
    }

    public boolean isVelocityProxy() {
        try {
            var global = GlobalConfiguration.get();
            return global != null && global.proxies != null && global.proxies.velocity != null
                && global.proxies.velocity.enabled;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public boolean isBungeeProxy() {
        try {
            return SpigotConfig.bungee;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public String proxyLabel() {
        if (isVelocityProxy()) return "velocity";
        if (isBungeeProxy()) return "bungee";
        return "";
    }

    public boolean usesEncryption() {
        if (isVelocityProxy() || isBungeeProxy()) return false;
        try {
            return ((CraftServer) Bukkit.getServer()).getServer().usesAuthentication();
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }

    public int compressionThreshold() {
        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            return server.getCompressionThreshold();
        } catch (RuntimeException | LinkageError ignored) {
            return 256;
        }
    }

    public ServerPlayer handleOf(Player player) {
        return player instanceof CraftPlayer cp ? cp.getHandle() : null;
    }

    public Channel channelOf(Player player) {
        ServerPlayer handle = handleOf(player);
        return handle != null ? handle.connection.connection.channel : null;
    }

    public boolean isFakeChannel(Channel channel) {
        return channel == null || !channel.isRegistered() || !channel.isActive() || channel.remoteAddress() == null;
    }

    public ServerLevel levelOf(World world) {
        return world instanceof CraftWorld cw ? cw.getHandle() : null;
    }

    public int playerTrackingRange(ServerLevel level) {
        try {
            return level.spigotConfig.playerTrackingRange;
        } catch (RuntimeException | LinkageError ignored) {
            return 48;
        }
    }

    public StructureManager createNoOpStructureManager(ServerLevel level) {
        return AbstractStructureManager.noOp(level);
    }

    public StructureManager createStructureManager(ServerLevel level, List<StructureStart> starts) {
        return AbstractStructureManager.of(level, starts);
    }

    public IsolatedGenWorld createIsolatedGenWorld() {
        return new IsolatedGenWorld();
    }

    public IsolatedGenWorld createIsolatedGenWorld(
        ServerLevel level, ProtoChunk proto, int cx, int cz, int seaLevel,
        BlockState belowBandFiller, IsolatedGenWorld.SpilloverSink spilloverSink
    ) {
        return new IsolatedGenWorld(level, proto, cx, cz, seaLevel, belowBandFiller, spilloverSink);
    }

    // ==================== Overridable Moonrise / Starlight Hooks ====================

    public int starlightLightVersion() { return SaveUtil.getLightVersion(); }

    public boolean hasStarlightVersionTag(CompoundTag tag) { return tag.contains(SaveUtil.STARLIGHT_VERSION_TAG); }

    public LevelChunk getFullChunkIfLoaded(ServerLevel level, int cx, int cz) {
        return level.moonrise$getFullChunkIfLoaded(cx, cz);
    }

    public boolean isConditionallyFullOpaque(BlockState state) {
        return state instanceof StarlightAbstractBlockState s && s.starlight$isConditionallyFullOpaque();
    }

    public SWMRNibbleArray[] skyNibbles(ChunkAccess chunk) { return chunk.starlight$getSkyNibbles(); }

    public SWMRNibbleArray[] blockNibbles(ChunkAccess chunk) { return chunk.starlight$getBlockNibbles(); }

    public DataLayer toVanillaNibbleFast(SWMRNibbleArray swmr) {
        return (swmr == null || swmr.isNullNibbleVisible() || swmr.isHiddenVisible()) ? null : swmr.toVanillaNibble();
    }

    public DataLayer toVanillaNibble(DataLayer data, int starlightState) {
        if (starlightState < 0) return data;
        try {
            return new SWMRNibbleArray(data == null ? null : data.getData(), starlightState).toVanillaNibble();
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    public void loadChunkDataAsync(ServerLevel level, int cx, int cz, BiConsumer<CompoundTag, Throwable> callback) {
        MoonriseRegionFileIO.loadDataAsync(
            level, cx, cz, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, callback, false, Priority.LOW
        );
    }

    /**
     * Binds a zero-IO region probe ONCE at store init, selecting the fastest compatible strategy:
     * <ul>
     *   <li>Standard Paper/Folia ({@code RegionFileStorage} + {@code RegionFile} return descriptor):
     *       direct typed {@code invokeinterface} + {@code IntBuffer} VarHandle with zero reflection and zero allocation.</li>
     *   <li>Linear / {@code AbstractRegionFile} forks (e.g. Leaf/Luminol/DivineMC changing the return type of
     *       {@code moonrise$getRegionFileIfLoaded(int, int)}): bound {@link MethodHandle} avoiding
     *       {@link NoSuchMethodError}, using {@code REGION_OFFSETS} for {@link RegionFile} and {@code hasChunk} otherwise.</li>
     * </ul>
     */
    public RegionStorageProbe resolveRegionStorageProbe(ServerLevel level) {
        try {
            var controller = level.moonrise$getChunkDataController();
            if (controller == null) return null;
            Object storage;
            try {
                storage = controller.getCache();
            } catch (LinkageError e) {
                Method getCache = findPublicMethod(controller.getClass(), "getCache", null);
                if (getCache == null) return null;
                storage = getCache.invoke(controller);
            }
            return bindRegionStorageProbe(storage);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static RegionStorageProbe bindRegionStorageProbe(Object storage) {
        if (storage == null) return null;
        try {
            Class<?> storageClass = storage.getClass();
            Method noIoMethod = findPublicMethod(storageClass, "moonrise$doesRegionFileNotExistNoIO", boolean.class, int.class, int.class);
            Method loadedMethod = findPublicMethod(storageClass, "moonrise$getRegionFileIfLoaded", null, int.class, int.class);
            if (loadedMethod == null) return null;

            // Only link StandardAnvil*Probe when the exact ChunkSystemRegionFileStorage interface descriptors match,
            // guaranteeing forks that widen moonrise$getRegionFileIfLoaded to AbstractRegionFile/IRegionFile never throw NoSuchMethodError.
            if (storage instanceof ChunkSystemRegionFileStorage cs
                && storageClass == RegionFileStorage.class
                && noIoMethod != null
                && ChunkSystemRegionFileStorage.class.getMethod("moonrise$doesRegionFileNotExistNoIO", int.class, int.class).getReturnType() == boolean.class
                && ChunkSystemRegionFileStorage.class.getMethod("moonrise$getRegionFileIfLoaded", int.class, int.class).getReturnType() == RegionFile.class) {
                return REGION_OFFSETS != null
                    ? new StandardAnvilOffsetsProbe(cs)
                    : new StandardAnvilHasChunkProbe(cs);
            }

            var lookup = MethodHandles.publicLookup();
            MethodHandle noIo = noIoMethod == null ? null
                : lookup.unreflect(noIoMethod).bindTo(storage).asType(methodType(boolean.class, int.class, int.class));
            MethodHandle getLoaded = lookup.unreflect(loadedMethod).bindTo(storage).asType(methodType(Object.class, int.class, int.class));
            Class<?> rfType = loadedMethod.getReturnType();
            Method hasChunkMethod = findPublicMethod(rfType, "hasChunk", boolean.class, ChunkPos.class);
            if (hasChunkMethod == null) hasChunkMethod = findPublicMethod(rfType, "doesChunkExist", boolean.class, ChunkPos.class);
            MethodHandle hasChunk = hasChunkMethod == null ? null
                : lookup.unreflect(hasChunkMethod).asType(methodType(boolean.class, Object.class, ChunkPos.class));
            if (hasChunk == null && REGION_OFFSETS == null) return null;
            return new DynamicRegionProbe(noIo, getLoaded, hasChunk);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findPublicMethod(Class<?> type, String name, Class<?> expectedReturn, Class<?>... params) {
        if (Modifier.isPublic(type.getModifiers())) {
            try {
                Method m = type.getMethod(name, params);
                if (Modifier.isPublic(m.getDeclaringClass().getModifiers())
                    && (expectedReturn == null || m.getReturnType() == expectedReturn)) {
                    return m;
                }
            } catch (NoSuchMethodException ignored) {}
        }
        for (Class<?> cur = type; cur != null; cur = cur.getSuperclass()) {
            for (Class<?> iface : cur.getInterfaces()) {
                Method found = findPublicMethod(iface, name, expectedReturn, params);
                if (found != null) return found;
            }
        }
        return null;
    }

    private record StandardAnvilOffsetsProbe(ChunkSystemRegionFileStorage storage) implements RegionStorageProbe {
        @Override
        public int probe(int cx, int cz) {
            if (storage.moonrise$doesRegionFileNotExistNoIO(cx, cz)) return -1;
            RegionFile rf = storage.moonrise$getRegionFileIfLoaded(cx, cz);
            return rf == null ? 0 : (((IntBuffer) REGION_OFFSETS.get(rf)).get((cx & 31) | ((cz & 31) << 5)) != 0 ? 1 : -1);
        }
    }

    private record StandardAnvilHasChunkProbe(ChunkSystemRegionFileStorage storage) implements RegionStorageProbe {
        @Override
        public int probe(int cx, int cz) {
            if (storage.moonrise$doesRegionFileNotExistNoIO(cx, cz)) return -1;
            RegionFile rf = storage.moonrise$getRegionFileIfLoaded(cx, cz);
            return rf == null ? 0 : (rf.hasChunk(new ChunkPos(cx, cz)) ? 1 : -1);
        }
    }

    private record DynamicRegionProbe(
        MethodHandle noIo, MethodHandle getLoaded, MethodHandle hasChunk
    ) implements RegionStorageProbe {
        @Override
        public int probe(int cx, int cz) {
            try {
                if (noIo != null && (boolean) noIo.invokeExact(cx, cz)) return -1;
                Object rf = getLoaded.invokeExact(cx, cz);
                if (rf == null) return 0;
                if (REGION_OFFSETS != null && rf instanceof RegionFile) {
                    return ((IntBuffer) REGION_OFFSETS.get(rf)).get((cx & 31) | ((cz & 31) << 5)) != 0 ? 1 : -1;
                }
                if (hasChunk != null) {
                    return (boolean) hasChunk.invokeExact(rf, new ChunkPos(cx, cz)) ? 1 : -1;
                }
                return 0;
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    public void scheduleLightLoad(ServerLevel level, int cx, int cz, Consumer<ChunkAccess> callback) {
        level.moonrise$getChunkTaskScheduler().scheduleChunkLoad(
            cx, cz, ChunkStatus.LIGHT, true, Priority.LOWER, callback
        );
    }

    public int sendViewDistance(ServerPlayer player) {
        try {
            int d = PlatformHooks.get().getSendViewDistance(player);
            if (d >= 2) return d;
        } catch (RuntimeException | LinkageError ignored) {}
        return Math.max(2, player.level().getServer().getPlayerList().getViewDistance());
    }

    public static boolean isChunkCleanOnDisk(ChunkAccess chunk) {
        return CHUNK_UNSAVED != null && chunk != null && chunk.isLightCorrect() && !(boolean) CHUNK_UNSAVED.get(chunk);
    }

    @SuppressWarnings("unchecked")
    public static Strategy<BlockState> blockStateStrategy(PalettedContainer<BlockState> container) {
        if (CONTAINER_STRATEGY == null) throw new IllegalStateException("Cannot resolve PalettedContainer.strategy");
        return (Strategy<BlockState>) CONTAINER_STRATEGY.get(container);
    }

    // ==================== Shared WorldGen Helpers ====================

    public static boolean isCustomTerrainGenerator(ServerLevel level, ChunkGenerator gen) {
        if (!(gen instanceof CustomChunkGenerator)) return false;
        org.bukkit.generator.ChunkGenerator bukkitGen = level.getWorld().getGenerator();
        return bukkitGen != null && !(bukkitGen.shouldGenerateNoise() && bukkitGen.shouldGenerateSurface());
    }

    public static void runCustomBukkitGenerator(
        ServerLevel level, org.bukkit.generator.ChunkGenerator bukkitGen, ProtoChunk proto, int cx, int cz
    ) {
        CraftChunkData chunkData = new CraftChunkData(level.getWorld(), proto);
        try {
            WorldgenRandom rng = new WorldgenRandom(new LegacyRandomSource(0L));
            rng.setLargeFeatureWithSalt(0L, cx, cz, 0);
            Random bukkitRng = new RandomSourceWrapper.RandomWrapper(rng);
            WorldInfo worldInfo = level.getWorld();
            if (!bukkitGen.shouldGenerateNoise()) bukkitGen.generateNoise(worldInfo, bukkitRng, cx, cz, chunkData);
            if (!bukkitGen.shouldGenerateSurface()) bukkitGen.generateSurface(worldInfo, bukkitRng, cx, cz, chunkData);
            if (!bukkitGen.shouldGenerateBedrock()) bukkitGen.generateBedrock(worldInfo, bukkitRng, cx, cz, chunkData);
        } finally {
            chunkData.breakLink();
        }
    }

    public static Holder<Biome> resolveBukkitBiome(
        BiomeProvider provider, WorldInfo worldInfo, int bx, int by, int bz, Holder<Biome> fallback
    ) {
        org.bukkit.block.Biome bukkitBiome = provider.getBiome(worldInfo, bx, by, bz);
        if (bukkitBiome == null) return fallback;
        Holder<Biome> holder = CraftBiome.bukkitToMinecraftHolder(bukkitBiome);
        return holder != null ? holder : fallback;
    }

    public static ChunkGenerator unwrapGenerator(ChunkGenerator gen) {
        for (int depth = 0; gen instanceof CustomChunkGenerator custom && depth < 4; depth++) {
            ChunkGenerator delegate = custom.getDelegate();
            if (delegate == null || delegate == gen) break;
            gen = delegate;
        }
        return gen;
    }

    public static boolean isMacroPlacedFeature(PlacedFeature pf, String path) {
        if (pf == null) return false;
        return pf.getFeatures().anyMatch(cf -> isMacroFeatureObject(INSTANCE.unwrapFeature(cf), path));
    }

    public static boolean isSnowAndFreezeFeature(PlacedFeature pf) {
        if (pf == null) return false;
        return pf.getFeatures().anyMatch(cf -> {
            Object f = INSTANCE.unwrapFeature(cf);
            for (Class<?> cls : SNOW_FREEZE_CLASSES) if (cls.isInstance(f)) return true;
            return false;
        });
    }

    public static boolean isStampBakableFeature(PlacedFeature pf, String path) {
        if (pf == null) return false;
        return pf.getFeatures().anyMatch(cf -> {
            Object f = INSTANCE.unwrapFeature(cf);
            if (f == null) return false;
            for (Class<?> cls : STAMP_BAKABLE_DIRECT) if (cls.isInstance(f)) return true;
            if (path != null && !path.isEmpty()) {
                for (Class<?> cls : MACRO_VEG_PATCH_CLASSES) {
                    if (cls.isInstance(f)) return path.contains("cactus") || path.contains("sugar_cane");
                }
            }
            return false;
        });
    }

    private static boolean isMacroFeatureObject(Object f, String path) {
        if (f == null) return false;
        for (Class<?> cls : MACRO_DIRECT_CLASSES) if (cls.isInstance(f)) return true;
        if (path != null && !path.isEmpty()) {
            for (Class<?> cls : MACRO_VEG_PATCH_CLASSES) {
                if (cls.isInstance(f)) return path.contains("cactus") || path.contains("sugar_cane") || path.contains("cave_vines");
            }
            for (Class<?> cls : MACRO_GLOWSTONE_CLASSES) {
                if (cls.isInstance(f)) return path.contains("glowstone");
            }
        }
        return false;
    }

    private static Class<?>[] resolveFeatureClasses(String... simpleNames) {
        ArrayList<Class<?>> resolved = new ArrayList<>(simpleNames.length);
        for (String name : simpleNames) {
            Class<?> cls = ReflectionKit.findClass("net.minecraft.world.level.levelgen.feature." + name);
            if (cls != null) resolved.add(cls);
        }
        return resolved.toArray(Class<?>[]::new);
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
                } catch (Error e) {
                    throw e;
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }
}
