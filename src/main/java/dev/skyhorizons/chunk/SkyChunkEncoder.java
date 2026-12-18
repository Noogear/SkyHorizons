package dev.skyhorizons.chunk;

import dev.skyhorizons.Settings;
import dev.skyhorizons.nms.PacketAccess;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.mojang.serialization.Codec;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap.Types;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class SkyChunkEncoder {
    private static final String BLOCK_ENTITIES_TAG = "block_entities";
    private static final Types[] KEPT_HEIGHTMAPS = {Types.WORLD_SURFACE, Types.MOTION_BLOCKING};

    // Pre-resolved block entity actions for O(1) single-lookup dispatch on hot paths.
    private static final byte ACTION_KEEP = 0;
    private static final byte ACTION_NO_TAG = 1;
    private static final byte ACTION_SKIP_LOSSLESS = 2;
    private static final byte ACTION_SKIP_LOSSY = 3;

    private record BeRule(BlockEntityType<?> type, byte action) {}

    // Cross-version BlockEntity handles: MC 26.4 uses HolderGetter.Provider, MC 26.3 uses HolderLookup.Provider.
    private static final MethodHandle BLOCK_ENTITY_LOAD = resolveBlockEntityHandle("loadStatic",
        MethodType.methodType(BlockEntity.class, BlockPos.class, BlockState.class, CompoundTag.class, RegistryAccess.class), true);
    private static final MethodHandle BLOCK_ENTITY_UPDATE = resolveBlockEntityHandle("getUpdateTag",
        MethodType.methodType(CompoundTag.class, RegistryAccess.class), false);

    private static MethodHandle resolveBlockEntityHandle(String name, MethodType type, boolean isStatic) {
        var lookup = MethodHandles.publicLookup();
        for (Class<?> provider : new Class<?>[]{HolderGetter.Provider.class, HolderLookup.Provider.class}) {
            MethodType sig = type.changeParameterType(type.parameterCount() - 1, provider);
            try {
                return isStatic
                    ? lookup.findStatic(BlockEntity.class, name, sig).asType(type)
                    : lookup.findVirtual(BlockEntity.class, name, sig).asType(type.insertParameterTypes(0, BlockEntity.class));
            } catch (NoSuchMethodException | IllegalAccessException ignored) {}
        }
        throw new IllegalStateException("Cannot resolve BlockEntity." + name);
    }

    private static BlockEntity loadBlockEntity(BlockPos pos, BlockState state, CompoundTag tag, RegistryAccess registries) {
        try {
            return (BlockEntity) BLOCK_ENTITY_LOAD.invokeExact(pos, state, tag, registries);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot load block entity", t);
        }
    }

    private static CompoundTag blockEntityUpdateTag(BlockEntity entity, RegistryAccess registries) {
        try {
            return (CompoundTag) BLOCK_ENTITY_UPDATE.invokeExact(entity, registries);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Cannot read block entity update tag", t);
        }
    }

    private record Entity(BlockPos pos, BlockEntityType<?> type, CompoundTag tag) {}
    public static final class Snapshot {
        public final LevelChunkSection[] sections;
        public final Map<Types, long[]> heights = new EnumMap<>(Types.class);
        final List<Entity> entities = new ArrayList<>();
        public final DataLayer[] sky, block;
        boolean stripped;
        boolean synthetic;
        public LevelChunkSection fastSection;
        public byte[] fastSectionBytes;
        public Snapshot(int n) {
            sections = new LevelChunkSection[n];
            sky = new DataLayer[n + 2];
            block = new DataLayer[n + 2];
        }

        public void reset() {
            Arrays.fill(sections, null);
            Arrays.fill(sky, null);
            Arrays.fill(block, null);
            heights.clear();
            entities.clear();
            stripped = false;
            synthetic = false;
            fastSection = null;
            fastSectionBytes = null;
        }
    }

    private static final ConcurrentHashMap<String, BlockState> SIMPLE_BLOCK_STATES = new ConcurrentHashMap<>(128);
    private static final Map<Registry<Biome>, ConcurrentHashMap<String, Holder<Biome>>> BIOME_HOLDER_CACHES =
        Collections.synchronizedMap(new WeakHashMap<>());

    private final ServerLevel level;
    private final PalettedContainerFactory containerFactory;
    private final Codec<PalettedContainer<BlockState>> blockStatesCodec;
    private final Codec<PalettedContainer<Holder<Biome>>> biomesCodec;
    private final Registry<Biome> biomeRegistry;
    private final ConcurrentHashMap<String, Holder<Biome>> biomeCache;
    private final SectionCompactor.AntiXray antiXray;
    private final Map<String, BeRule> byName = new HashMap<>();
    private final Reference2ByteOpenHashMap<BlockEntityType<?>> typeActions = new Reference2ByteOpenHashMap<>();
    private final int version = SharedConstants.getCurrentVersion().dataVersion().version();
    private final int lightVersion = SaveUtil.getLightVersion();
    private final net.minecraft.network.codec.StreamCodec<RegistryFriendlyByteBuf, BlockEntityType<?>> entityCodec =
        ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE);
    private byte[] legacyAir;
    private final int count, min, threshold, chunkCompressionLevel, airCompressionLevel;
    private final boolean hasSky;
    private final LevelChunkSection air;
    private final byte[] airSectionBytes;
    private int packetId = -1;
    private int forgetPacketId = -1;
    public final byte[] forgetPrefix;
    public final byte[] forgetFramedPrefix;
    public final ChunkFrame empty;
    public ChunkFrame.EmptyTemplate airTemplate;

    SkyChunkEncoder(ServerLevel level, Settings config) {
        this.level = level;
        this.containerFactory = level.palettedContainerFactory();
        this.blockStatesCodec = containerFactory.blockStatesContainerCodec();
        this.biomesCodec = containerFactory.biomeContainerRWCodec();
        this.biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        this.biomeCache = BIOME_HOLDER_CACHES.computeIfAbsent(this.biomeRegistry, r -> new ConcurrentHashMap<>(64));
        this.antiXray = SectionCompactor.AntiXray.fromLevel(level);
        this.typeActions.defaultReturnValue(ACTION_KEEP);
        var stripCfg = config.strip();
        for (var type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
            var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
            byte action = ACTION_KEEP;
            if (id.getNamespace().equals("minecraft")) {
                String name = id.getPath();
                if (strip(name, stripCfg)) {
                    action = (stripCfg.far() && stripCfg.farBlocks().contains(name))
                        ? ACTION_SKIP_LOSSY : ACTION_SKIP_LOSSLESS;
                } else if (stripCfg.noTagBlocks().contains(name)) {
                    action = ACTION_NO_TAG;
                }
                if (action != ACTION_KEEP) typeActions.put(type, action);
                var rule = new BeRule(type, action);
                byName.put(id.toString(), rule);
                byName.put(name, rule);
            } else {
                byName.put(id.toString(), new BeRule(type, ACTION_KEEP));
            }
        }
        min = level.getMinSectionY();
        count = level.getSectionsCount();
        threshold = level.getServer().getCompressionThreshold();
        chunkCompressionLevel = config.resolveChunkCompressionLevel();
        airCompressionLevel = config.airCompressionLevel();
        hasSky = level.dimensionType().hasSkyLight();
        var biome = switch (level.getWorld().getEnvironment()) {
            case NETHER -> Biomes.NETHER_WASTES;
            case THE_END -> Biomes.THE_END;
            default -> Biomes.PLAINS;
        };
        var holder = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(biome);
        air = new LevelChunkSection(
            containerFactory.createForBlockStates(),
            new PalettedContainer<>(holder, containerFactory.biomeStrategy())
        );
        airSectionBytes = preEncodeSection(air);
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.equals(GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT)) packetId = id;
            else if (type.equals(GamePacketTypes.CLIENTBOUND_FORGET_LEVEL_CHUNK)) forgetPacketId = id;
        });
        if (packetId < 0) throw new IllegalStateException("Chunk packet ID unavailable");
        if (forgetPacketId >= 0 && (threshold < 0 || threshold > 16)) {
            var tmp = Unpooled.buffer(6);
            try {
                if (threshold >= 0) net.minecraft.network.VarInt.write(tmp, 0);
                net.minecraft.network.VarInt.write(tmp, forgetPacketId);
                byte[] prefix = new byte[tmp.readableBytes()];
                tmp.readBytes(prefix);
                forgetPrefix = prefix;
                forgetFramedPrefix = ChunkFrame.prependLength(prefix, prefix.length + 8);
            } finally {
                tmp.release();
            }
        } else {
            forgetPrefix = null;
            forgetFramedPrefix = null;
        }
        empty = buildEmptyTemplate();
    }


    // Builds the shared empty-air chunk template starting from 0 heightmaps and Vanilla dual-zero light masks.
    // Adds only the minimum client-visible heightmaps needed to cross the compression threshold for 9-level zlib,
    // or falls back to 0 heightmaps when compression cannot be triggered (threshold exceeds max padded size).
    private ChunkFrame buildEmptyTemplate() {
        var snapshot = new Snapshot(count);
        if (threshold < 0) {
            // Proxy/Velocity mode: 1 empty heightmap (~509 B) lets upstream proxy compress at default 256/512 thresholds.
            snapshot.heights.put(Types.WORLD_SURFACE, emptyHeightmapArray());
            return pack(0, 0, snapshot, true);
        }
        ChunkFrame candidate = pack(0, 0, snapshot, true);
        if (candidate.bytes() >= threshold) return candidate;

        long[] heightmap = emptyHeightmapArray();
        for (Types type : Types.values()) {
            if (!type.sendToClient()) continue;
            snapshot.heights.put(type, heightmap);
            candidate = pack(0, 0, snapshot, true);
            if (candidate.bytes() >= threshold) return candidate;
        }
        snapshot.heights.clear();
        return pack(0, 0, snapshot, true);
    }

    private long[] emptyHeightmapArray() {
        int heightBits = net.minecraft.util.Mth.ceillog2(level.getHeight() + 1);
        int valuesPerLong = 64 / heightBits;
        return new long[(256 + valuesPerLong - 1) / valuesPerLong];
    }

    public boolean hasAntiXray() {
        return antiXray != null;
    }

    ChunkFrame legacyEmpty(int x, int z) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(legacyAir.clone()), level.registryAccess());
        try {
            buf.setInt(0, x).setInt(4, z);
            var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            packet.setReady(true);
            return new ChunkFrame(packet, empty.bytes(), empty.threshold(), null, ChunkFrame.AIR, true);
        } finally {
            buf.release();
        }
    }

    enum DiskStatus { OK, NEEDS_LIGHT, UNAVAILABLE }

    record DiskResult(DiskStatus status, ChunkFrame frame) {
        static final DiskResult NEEDS_LIGHT = new DiskResult(DiskStatus.NEEDS_LIGHT, null);
        static final DiskResult UNAVAILABLE = new DiskResult(DiskStatus.UNAVAILABLE, null);
        static DiskResult ok(ChunkFrame frame) { return new DiskResult(DiskStatus.OK, frame); }
    }

    public static boolean allAir(ChunkAccess chunk) {
        for (var section : chunk.getSections()) if (!section.hasOnlyAir()) return false;
        if (chunk instanceof LevelChunk lc) return lc.getBlockEntities().isEmpty();
        if (chunk instanceof ProtoChunk pc) return pc.getBlockEntities().isEmpty() && pc.getBlockEntityNbts().isEmpty();
        return chunk.getBlockEntitiesPos().isEmpty();
    }

    // Accepts matching Starlight version or Paper v10 full chunks on Leaf v11, requiring a valid ByteTag isLightOn.
    static boolean hasValidDiskLight(CompoundTag tag, int runtimeVersion, boolean fullChunk) {
        if (tag.contains(SaveUtil.STARLIGHT_VERSION_TAG)) {
            int saved = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
            boolean compatible = saved == runtimeVersion || (saved == 10 && runtimeVersion == 11 && fullChunk);
            return compatible && tag.get(SerializableChunkData.IS_LIGHT_ON_TAG) instanceof ByteTag;
        }
        return tag.getBooleanOr(SerializableChunkData.IS_LIGHT_ON_TAG, false);
    }

    // MC 26.4 biome-only retrogen of previously FULL terrain (status=minecraft:noise_biomes, target=minecraft:full).
    static boolean isBiomeOnlyRetrogen(CompoundTag tag) {
        String status = tag.getStringOr("status", "");
        if (!status.equals("minecraft:noise_biomes") && !status.equals("noise_biomes")) return false;
        if (!(tag.get("retrogen") instanceof CompoundTag retrogen)) return false;
        if (retrogen.getBooleanOr("has_below_zero_retrogen", false)) return false;
        String target = retrogen.getStringOr("target_status", "");
        if (!target.equals("minecraft:full") && !target.equals("full")) return false;
        ListTag rerun = retrogen.getListOrEmpty("statuses_to_rerun");
        if (rerun.size() != 1) return false;
        String only = rerun.getStringOr(0, "");
        return only.equals("minecraft:biomes") || only.equals("biomes");
    }

    static boolean strip(String name, boolean logic, boolean far) {
        return strip(name, new Settings.Strip(logic, far,
            Settings.Strip.DEFAULT_LOGIC, Settings.Strip.DEFAULT_FAR, Settings.Strip.DEFAULT_NO_TAG));
    }

    static boolean strip(String name, Settings.Strip strip) {
        return strip.logic() && strip.logicBlocks().contains(name)
            || strip.far() && strip.farBlocks().contains(name);
    }

    // Remove per-tick volatile NBT counters (e.g. Spawner Delay) so unchanged chunks keep a stable fingerprint even when strip=off.
    static CompoundTag normalizeVolatileNbt(CompoundTag tag) {
        tag.remove("Delay");
        return tag;
    }

    private void add(Snapshot snap, BlockEntity entity) {
        var type = entity.getType();
        byte action = typeActions.getByte(type);
        if (action >= ACTION_SKIP_LOSSLESS) {
            if (action == ACTION_SKIP_LOSSY) snap.stripped = true;
            return;
        }
        CompoundTag tag = null;
        if (action == ACTION_KEEP) {
            var raw = entity.sanitizeSentNbt(blockEntityUpdateTag(entity, level.registryAccess()));
            if (raw != null && !raw.isEmpty()) {
                tag = raw;
            }
        }
        snap.entities.add(new Entity(entity.getBlockPos().immutable(), type, tag == null || tag.isEmpty() ? null : tag));
    }

    private void addFromNbt(Snapshot snap, int x, int z, BlockPos pos, CompoundTag be) {
        var rule = byName.get(be.getStringOr("id", ""));
        if (rule == null) return;
        if (rule.action >= ACTION_SKIP_LOSSLESS) {
            if (rule.action == ACTION_SKIP_LOSSY) snap.stripped = true;
            return;
        }
        int i = (pos.getY() >> 4) - min;
        if (pos.getX() >> 4 != x || pos.getZ() >> 4 != z || i < 0 || i >= count || snap.sections[i] == null) return;
        var state = snap.sections[i].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        if (!rule.type.isValid(state)) return;
        if (rule.action == ACTION_NO_TAG) {
            snap.entities.add(new Entity(pos, rule.type, null));
        } else {
            var entity = loadBlockEntity(pos, state, be, level.registryAccess());
            if (entity != null) add(snap, entity);
        }
    }

    Snapshot capture(ChunkAccess chunk, int x, int z) {
        if (!chunk.isLightCorrect()) throw new IllegalStateException("Lighting pending");
        var snap = new Snapshot(count);
        for (int i = 0; i < count; i++) {
            var section = chunk.getSections()[i];
            if (!section.hasOnlyAir()) snap.sections[i] = section.copy();
        }
        chunk.getHeightmaps().forEach(e -> {
            if (keep(e.getKey())) snap.heights.put(e.getKey(), e.getValue().getRawData().clone());
        });
        if (chunk instanceof LevelChunk lc) {
            for (var entity : lc.getBlockEntities().values()) add(snap, entity);
        } else if (chunk instanceof ProtoChunk pc) {
            for (var entity : pc.getBlockEntities().values()) add(snap, entity);
            if (!pc.getBlockEntityNbts().isEmpty()) {
                for (var entry : pc.getBlockEntityNbts().entrySet()) {
                    addFromNbt(snap, x, z, entry.getKey().immutable(), entry.getValue());
                }
            }
        }
        SWMRNibbleArray[] skyNibbles = hasSky ? chunk.starlight$getSkyNibbles() : null;
        SWMRNibbleArray[] blockNibbles = chunk.starlight$getBlockNibbles();
        for (int i = 0; i < count + 2; i++) {
            if (skyNibbles != null && i < skyNibbles.length && skyNibbles[i] != null)
                snap.sky[i] = skyNibbles[i].toVanillaNibble();
            if (blockNibbles != null && i < blockNibbles.length && blockNibbles[i] != null)
                snap.block[i] = blockNibbles[i].toVanillaNibble();
        }
        return snap;
    }

    private static boolean keep(Types type) { return type == Types.WORLD_SURFACE || type == Types.MOTION_BLOCKING; }

    // Direct NBT extraction bypassing SerializableChunkData.parse() to skip entities, ticks, structures,
    // carving masks, blending data, and unused heightmaps on offline chunk reads.
    static DiskStatus classifyDiskLight(CompoundTag tag, int runtimeVersion) {
        boolean biomeRetrogen = isBiomeOnlyRetrogen(tag);
        ChunkStatus status = SerializableChunkData.getChunkStatusFromTag(tag);
        if (status == null || (!biomeRetrogen && !status.isOrAfter(ChunkStatus.LIGHT))) return DiskStatus.UNAVAILABLE;
        boolean fullChunk = biomeRetrogen || status == ChunkStatus.FULL;
        if (hasValidDiskLight(tag, runtimeVersion, fullChunk)) return DiskStatus.OK;
        return fullChunk ? DiskStatus.NEEDS_LIGHT : DiskStatus.UNAVAILABLE;
    }

    ChunkFrame disk(int x, int z, CompoundTag tag) {
        return diskResult(x, z, tag).frame();
    }

    DiskResult diskResult(int x, int z, CompoundTag tag) {
        int v = tag.getIntOr("DataVersion", -1);
        if (v < 0 || v > version) throw new IllegalArgumentException("Unsupported chunk data version " + v);
        if (v != version) tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag.copy());
        if (tag.getIntOr(SerializableChunkData.X_POS_TAG, Integer.MIN_VALUE) != x
            || tag.getIntOr(SerializableChunkData.Z_POS_TAG, Integer.MIN_VALUE) != z)
            throw new IllegalArgumentException("Chunk coordinate mismatch");

        DiskStatus lightStatus = classifyDiskLight(tag, lightVersion);
        if (lightStatus == DiskStatus.UNAVAILABLE) return DiskResult.UNAVAILABLE;
        if (lightStatus == DiskStatus.NEEDS_LIGHT) return DiskResult.NEEDS_LIGHT;
        boolean starlight = tag.contains(SaveUtil.STARLIGHT_VERSION_TAG);

        var snap = new Snapshot(count);
        boolean nonEmpty = extractSectionsDirect(tag, snap, starlight, min, count, hasSky,
            containerFactory, blockStatesCodec, biomesCodec, biomeRegistry, biomeCache);
        ListTag blockEntities = tag.getListOrEmpty(BLOCK_ENTITIES_TAG);
        if (!nonEmpty && blockEntities.isEmpty()) return DiskResult.ok(empty);

        extractHeightmapsDirect(tag, snap.heights);
        for (int idx = 0, len = blockEntities.size(); idx < len; idx++) {
            var opt = blockEntities.getCompound(idx);
            if (opt.isEmpty()) continue;
            CompoundTag be = opt.get();
            var rule = byName.get(be.getStringOr("id", ""));
            if (rule == null) continue;
            if (rule.action >= ACTION_SKIP_LOSSLESS) {
                if (rule.action == ACTION_SKIP_LOSSY) snap.stripped = true;
                continue;
            }
            var pos = new BlockPos(be.getIntOr("x", Integer.MIN_VALUE), be.getIntOr("y", Integer.MIN_VALUE),
                be.getIntOr("z", Integer.MIN_VALUE));
            int i = (pos.getY() >> 4) - min;
            if (pos.getX() >> 4 != x || pos.getZ() >> 4 != z || i < 0 || i >= count || snap.sections[i] == null) continue;
            var state = snap.sections[i].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            if (!rule.type.isValid(state)) continue;
            if (rule.action == ACTION_NO_TAG) {
                snap.entities.add(new Entity(pos, rule.type, null));
            } else {
                var entity = loadBlockEntity(pos, state, be, level.registryAccess());
                if (entity != null) add(snap, entity);
            }
        }
        return DiskResult.ok(pack(x, z, snap, false));
    }

    public static boolean extractSectionsDirect(
        CompoundTag tag, Snapshot snap, boolean starlight, int min, int count, boolean hasSky,
        PalettedContainerFactory factory,
        Codec<PalettedContainer<BlockState>> blockStatesCodec,
        Codec<PalettedContainer<Holder<Biome>>> biomesCodec
    ) {
        return extractSectionsDirect(tag, snap, starlight, min, count, hasSky,
            factory, blockStatesCodec, biomesCodec, null, null);
    }

    public static boolean extractSectionsDirect(
        CompoundTag tag, Snapshot snap, boolean starlight, int min, int count, boolean hasSky,
        PalettedContainerFactory factory,
        Codec<PalettedContainer<BlockState>> blockStatesCodec,
        Codec<PalettedContainer<Holder<Biome>>> biomesCodec,
        Registry<Biome> biomeRegistry,
        ConcurrentHashMap<String, Holder<Biome>> biomeCache
    ) {
        ListTag sectionTags = tag.getListOrEmpty(SerializableChunkData.SECTIONS_TAG);
        boolean nonEmpty = false;
        for (int idx = 0, len = sectionTags.size(); idx < len; idx++) {
            var opt = sectionTags.getCompound(idx);
            if (opt.isEmpty()) continue;
            CompoundTag sectionTag = opt.get();
            byte sectionY = sectionTag.getByteOr("Y", Byte.MIN_VALUE);
            if (sectionY == Byte.MIN_VALUE && !sectionTag.contains("Y")) continue;
            int i = sectionY - min;
            if (i >= 0 && i < count) {
                PalettedContainer<BlockState> blocks = sectionTag.get("block_states") instanceof CompoundTag blocksTag
                    ? parseBlockStatesFast(blocksTag, factory, blockStatesCodec)
                    : factory.createForBlockStates();
                PalettedContainer<Holder<Biome>> biomes = sectionTag.get("biomes") instanceof CompoundTag biomesTag
                    ? (biomeRegistry != null
                        ? parseBiomesFast(biomesTag, factory, biomeRegistry, biomeCache, biomesCodec)
                        : biomesCodec.parse(NbtOps.INSTANCE, biomesTag).getOrThrow())
                    : factory.createForBiomes();
                LevelChunkSection section = new LevelChunkSection(blocks, biomes);
                snap.sections[i] = section;
                if (!section.hasOnlyAir()) nonEmpty = true;
            }
            if (i < -1 || i > count) continue;
            DataLayer blockData = sectionTag.get(SerializableChunkData.BLOCK_LIGHT_TAG) instanceof ByteArrayTag bt
                ? new DataLayer(bt.getAsByteArray()) : null;
            DataLayer skyData = hasSky && sectionTag.get(SerializableChunkData.SKY_LIGHT_TAG) instanceof ByteArrayTag st
                ? new DataLayer(st.getAsByteArray()) : null;
            if (starlight) {
                if (hasSky) snap.sky[i + 1] = layer(skyData, sectionTag.getIntOr(SaveUtil.SKYLIGHT_STATE_TAG, -1));
                snap.block[i + 1] = layer(blockData, sectionTag.getIntOr(SaveUtil.BLOCKLIGHT_STATE_TAG, -1));
            } else {
                if (hasSky) snap.sky[i + 1] = skyData;
                snap.block[i + 1] = blockData;
            }
        }
        return nonEmpty;
    }

    public static PalettedContainer<BlockState> parseBlockStatesFast(
        CompoundTag blocksTag, PalettedContainerFactory factory, Codec<PalettedContainer<BlockState>> fallbackCodec
    ) {
        if (blocksTag.get("palette") instanceof ListTag paletteTag) {
            int size = paletteTag.size();
            if (size == 1 && !blocksTag.contains("data")) {
                BlockState state = parseBlockStateEntry(paletteTag.get(0));
                if (state != null) {
                    return new PalettedContainer<>(state, factory.blockStatesStrategy());
                }
            } else if (size > 1 && blocksTag.get("data") instanceof LongArrayTag dataTag) {
                List<BlockState> entries = new ArrayList<>(size);
                boolean ok = true;
                for (int i = 0; i < size; i++) {
                    BlockState state = parseBlockStateEntry(paletteTag.get(i));
                    if (state == null) {
                        ok = false;
                        break;
                    }
                    entries.add(state);
                }
                if (ok) {
                    var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
                    var result = PalettedContainer.unpack(factory.blockStatesStrategy(), packed, factory.defaultBlockState(), null);
                    if (result.isSuccess()) {
                        return result.getOrThrow();
                    }
                }
            }
        }
        return fallbackCodec.parse(NbtOps.INSTANCE, blocksTag).getOrThrow();
    }

    private static BlockState parseBlockStateEntry(Tag rawEntry) {
        if (rawEntry instanceof StringTag st) {
            return resolveSimpleBlockState(st.value());
        }
        if (!(rawEntry instanceof CompoundTag entry)) return null;
        // MC 26.1+ encodes property-bearing states as {id, properties}; support legacy {Name, Properties} too.
        String name = entry.getStringOr("id", "");
        Tag propsTag;
        if (!name.isEmpty()) {
            propsTag = entry.get("properties");
        } else {
            name = entry.getStringOr("Name", "");
            if (name.isEmpty()) return null;
            propsTag = entry.get("Properties");
        }
        BlockState state = resolveSimpleBlockState(name);
        if (state == null) return null;
        if (propsTag == null) return state;
        if (!(propsTag instanceof CompoundTag props)) return null;
        if (props.isEmpty()) return state;
        StateDefinition<Block, BlockState> def = state.getBlock().getStateDefinition();
        for (String key : props.keySet()) {
            Property<?> prop = def.getProperty(key);
            if (prop == null) return null;
            String val = props.getStringOr(key, null);
            if (val == null) return null;
            state = applyProperty(state, prop, val);
            if (state == null) return null;
        }
        return state;
    }

    private static BlockState resolveSimpleBlockState(String name) {
        BlockState cached = SIMPLE_BLOCK_STATES.get(name);
        if (cached != null) return cached;
        Identifier id = Identifier.tryParse(name);
        if (id == null) return null;
        var opt = BuiltInRegistries.BLOCK.getOptional(id);
        if (opt.isEmpty()) return null;
        BlockState state = opt.get().defaultBlockState();
        SIMPLE_BLOCK_STATES.put(name, state);
        return state;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState applyProperty(BlockState state, Property prop, String rawValue) {
        var parsed = prop.getValue(rawValue);
        return parsed.isPresent() ? state.setValue(prop, (Comparable) parsed.get()) : null;
    }

    public static PalettedContainer<Holder<Biome>> parseBiomesFast(
        CompoundTag biomesTag, PalettedContainerFactory factory,
        Registry<Biome> biomeRegistry, ConcurrentHashMap<String, Holder<Biome>> cache,
        Codec<PalettedContainer<Holder<Biome>>> fallbackCodec
    ) {
        if (biomesTag.get("palette") instanceof ListTag paletteTag) {
            int size = paletteTag.size();
            if (size == 1 && !biomesTag.contains("data")) {
                Holder<Biome> holder = paletteTag.get(0) instanceof StringTag st ? resolveBiomeHolder(st.value(), biomeRegistry, cache) : null;
                if (holder != null) {
                    return new PalettedContainer<>(holder, factory.biomeStrategy());
                }
            } else if (size > 1 && biomesTag.get("data") instanceof LongArrayTag dataTag) {
                List<Holder<Biome>> entries = new ArrayList<>(size);
                boolean ok = true;
                for (int i = 0; i < size; i++) {
                    Holder<Biome> holder = paletteTag.get(i) instanceof StringTag st ? resolveBiomeHolder(st.value(), biomeRegistry, cache) : null;
                    if (holder == null) {
                        ok = false;
                        break;
                    }
                    entries.add(holder);
                }
                if (ok) {
                    var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
                    var result = PalettedContainer.unpack(factory.biomeStrategy(), packed, factory.defaultBiome(), null);
                    if (result.isSuccess()) {
                        return result.getOrThrow();
                    }
                }
            }
        }
        return fallbackCodec.parse(NbtOps.INSTANCE, biomesTag).getOrThrow();
    }

    private static Holder<Biome> resolveBiomeHolder(
        String name, Registry<Biome> biomeRegistry, ConcurrentHashMap<String, Holder<Biome>> cache
    ) {
        if (name.isEmpty()) return null;
        Holder<Biome> cached = cache != null ? cache.get(name) : null;
        if (cached != null) return cached;
        Identifier id = Identifier.tryParse(name);
        if (id == null) return null;
        var opt = biomeRegistry.get(ResourceKey.create(Registries.BIOME, id));
        if (opt.isEmpty()) return null;
        Holder<Biome> holder = opt.get();
        if (cache != null) cache.put(name, holder);
        return holder;
    }

    public static void extractHeightmapsDirect(CompoundTag tag, Map<Types, long[]> out) {
        CompoundTag heightmaps = tag.getCompoundOrEmpty(SerializableChunkData.HEIGHTMAPS_TAG);
        if (heightmaps.isEmpty()) return;
        for (Types type : KEPT_HEIGHTMAPS) {
            if (heightmaps.get(type.getSerializationKey()) instanceof LongArrayTag arr) {
                out.put(type, arr.getAsLongArray());
            }
        }
    }

    static DataLayer layer(DataLayer data, int state) {
        if (state < 0) return data;
        try {
            return new SWMRNibbleArray(data == null ? null : data.getData(), state).toVanillaNibble();
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    private static final byte[] ZERO = new byte[2048];

    private static final class PackScratch {
        final BitSet sky = new BitSet(32);
        final BitSet block = new BitSet(32);
        final BitSet darkSky = new BitSet(32);
        final BitSet darkBlock = new BitSet(32);
        final ArrayList<byte[]> skyList = new ArrayList<>(32);
        final ArrayList<byte[]> blockList = new ArrayList<>(32);

        void reset() {
            sky.clear();
            block.clear();
            darkSky.clear();
            darkBlock.clear();
            skyList.clear();
            blockList.clear();
        }
    }

    private static final ThreadLocal<PackScratch> PACK_SCRATCH = ThreadLocal.withInitial(PackScratch::new);

    static List<byte[]> lights(DataLayer[] layers, BitSet mask, BitSet dark) {
        return lights(layers, mask, dark, new ArrayList<>());
    }

    static List<byte[]> lights(DataLayer[] layers, BitSet mask, BitSet dark, ArrayList<byte[]> result) {
        return lights(layers, mask, dark, result, false);
    }

    static List<byte[]> lights(DataLayer[] layers, BitSet mask, BitSet dark, ArrayList<byte[]> result, boolean skipZeroCheck) {
        for (int i = 0; i < layers.length; i++) {
            var layer = layers[i];
            // Vanilla leaves both masks clear for missing layers.
            if (layer == null) continue;
            byte[] data = layer.isEmpty() ? null : layer.getData();
            if (data == null || (!skipZeroCheck && Arrays.equals(data, ZERO))) dark.set(i);
            else {
                mask.set(i);
                result.add(data);
            }
        }
        return result;
    }

    public byte[] preEncodeSection(LevelChunkSection section) {
        int serializedSize = section.getSerializedSize();
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(serializedSize), level.registryAccess());
        try {
            section.write(buf, null, 0);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    /**
     * Compiles a reusable coordinate-patchable wire template (e.g. single-biome deep ocean or flat world)
     * compressed once at maximum ratio; subsequent chunks materialize in &lt; 50 ns without Deflater or CRC32C.
     */
    public ChunkFrame.EmptyTemplate compileSyntheticTemplate(Snapshot snap) {
        snap.stripped = true;
        snap.synthetic = true;
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(16384), level.registryAccess());
        try {
            int start = writeSnapshotBody(buf, 0, 0, snap, false);
            int bytes = buf.writerIndex();
            if (threshold < 0) return ChunkFrame.EmptyTemplate.raw(buf, start);
            if (bytes >= threshold) return new ChunkFrame.EmptyTemplate(buf, start, java.util.zip.Deflater.BEST_COMPRESSION);
            return ChunkFrame.EmptyTemplate.uncompressed(buf, start);
        } finally {
            buf.release();
        }
    }

    public ChunkFrame instantiateSyntheticTemplate(ChunkFrame.EmptyTemplate template, int x, int z) {
        byte[] wire = template.materializeFramed(x, z);
        return new ChunkFrame(null, template.uncompressedBytes(), threshold, template.idLength(), wire, ChunkFrame.SYNTHETIC, false);
    }

    public ChunkFrame packSynthetic(int x, int z, Snapshot snap) {
        snap.stripped = true;
        snap.synthetic = true;
        return pack(x, z, snap, false);
    }

    private int writeSnapshotBody(RegistryFriendlyByteBuf buf, int x, int z, Snapshot snap, boolean template) {
        buf.writeVarInt(packetId);
        int start = buf.writerIndex();
        buf.writeInt(x).writeInt(z);
        buf.writeVarInt(snap.heights.size());
        snap.heights.forEach((type, data) -> {
            Types.STREAM_CODEC.encode(buf, type);
            ByteBufCodecs.LONG_ARRAY.encode(buf, data);
        });
        LevelChunkSection fastSec = snap.fastSection;
        byte[] fastBytes = snap.fastSectionBytes;
        int size = 0;
        for (int i = 0; i < count; i++) {
            LevelChunkSection s = snap.sections[i];
            if (s == null || s == air) {
                snap.sections[i] = air;
                size += airSectionBytes.length;
            } else if (fastSec != null && s == fastSec) {
                size += fastBytes.length;
            } else {
                if (!template && !snap.synthetic && SectionCompactor.compactAndObfuscate(s, min + i, antiXray)) {
                    snap.stripped = true;
                }
                size += s.getSerializedSize();
            }
        }
        buf.writeVarInt(size);
        for (int i = 0; i < count; i++) {
            LevelChunkSection s = snap.sections[i];
            if (s == air) {
                buf.writeBytes(airSectionBytes);
            } else if (fastSec != null && s == fastSec) {
                buf.writeBytes(fastBytes);
            } else {
                s.write(buf, null, i);
            }
        }
        buf.writeVarInt(snap.entities.size());
        for (Entity e : snap.entities) {
            buf.writeByte((e.pos.getX() & 15) << 4 | (e.pos.getZ() & 15));
            buf.writeShort(e.pos.getY());
            entityCodec.encode(buf, e.type);
            CompoundTag nbt = e.tag != null ? normalizeVolatileNbt(e.tag) : null;
            ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(buf, Optional.ofNullable(nbt == null || nbt.isEmpty() ? null : nbt));
        }
        PackScratch scratch = PACK_SCRATCH.get();
        scratch.reset();
        boolean skipZero = snap.synthetic;
        PacketAccess.light(buf, scratch.sky, scratch.block, scratch.darkSky, scratch.darkBlock,
            lights(snap.sky, scratch.sky, scratch.darkSky, scratch.skyList, skipZero),
            lights(snap.block, scratch.block, scratch.darkBlock, scratch.blockList, skipZero));
        return start;
    }

    ChunkFrame pack(int x, int z, Snapshot snap, boolean template) {
        int levelToUse = template ? airCompressionLevel : (snap.synthetic ? java.util.zip.Deflater.BEST_SPEED : chunkCompressionLevel);
        var buf = new RegistryFriendlyByteBuf(
            ChunkFrame.allocateEncodeBuffer(65536, 2_000_000, threshold, levelToUse),
            level.registryAccess()
        );
        try {
            int start = writeSnapshotBody(buf, x, z, snap, template);
            int bytes = buf.writerIndex();
            if (template) {
                if (threshold < 0) airTemplate = ChunkFrame.EmptyTemplate.raw(buf, start);
                else if (bytes >= threshold) airTemplate = new ChunkFrame.EmptyTemplate(buf, start, airCompressionLevel);
                else airTemplate = ChunkFrame.EmptyTemplate.uncompressed(buf, start);
            }
            long fingerprint = template ? ChunkFrame.AIR : (snap.synthetic ? ChunkFrame.SYNTHETIC : ChunkFrame.fingerprint(buf));
            byte[] wire = template ? null : ChunkFrame.encodeWire(buf, threshold, levelToUse);
            if (template && !PacketAccess.MODERN) {
                legacyAir = new byte[bytes - start];
                buf.getBytes(start, legacyAir);
            }
            ClientboundLevelChunkWithLightPacket packet = null;
            if (template) {
                buf.readerIndex(start);
                packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
                if (buf.isReadable()) throw new IllegalStateException("Trailing chunk data");
                packet.setReady(true);
            }
            return new ChunkFrame(packet, bytes, threshold, start, wire, fingerprint, template || !snap.stripped);
        } finally {
            buf.release();
        }
    }

    public net.minecraft.core.RegistryAccess registryAccess() {
        return level.registryAccess();
    }
}
