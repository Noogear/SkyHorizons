package dev.skyhorizons;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap.Types;

import java.util.*;

final class SkyChunkEncoder {
    private static final Set<String> LOGIC = Set.of("hopper", "barrel", "furnace", "blast_furnace", "smoker",
        "dispenser", "dropper", "crafter", "brewing_stand", "comparator", "jukebox", "chiseled_bookshelf",
        "sculk_sensor", "sculk_catalyst", "sculk_shrieker", "beehive", "bee_nest", "command_block", "jigsaw");
    private static final Set<String> FAR = Set.of("sign", "hanging_sign", "lectern", "mob_spawner", "spawner");
    private static final Set<String> NO_TAG = Set.of("chest", "trapped_chest", "shulker_box");
    private static final byte[] FULL = new byte[2048];
    static { Arrays.fill(FULL, (byte) 0xff); }

    private record Entity(BlockPos pos, BlockEntityType<?> type, CompoundTag tag) {}
    record Snapshot(LevelChunkSection[] sections, Map<Types, long[]> heights, List<Entity> entities,
                    DataLayer[] sky, DataLayer[] block) {
        Snapshot(int n) {
            this(new LevelChunkSection[n], new EnumMap<>(Types.class), new ArrayList<>(),
                new DataLayer[n + 2], new DataLayer[n + 2]);
        }
    }

    private final ServerLevel level;
    private final Map<String, BlockEntityType<?>> byName = new HashMap<>();
    private final Set<BlockEntityType<?>> skipped = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<BlockEntityType<?>> noTag = Collections.newSetFromMap(new IdentityHashMap<>());
    private final int version = SharedConstants.getCurrentVersion().dataVersion().version();
    private final int lightVersion = SaveUtil.getLightVersion();
    private final net.minecraft.network.codec.StreamCodec<RegistryFriendlyByteBuf, BlockEntityType<?>> entityCodec =
        ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE);
    private byte[] legacyAir;
    private final int count, min, threshold;
    private final boolean hasSky;
    private final LevelChunkSection air;
    private int packetId = -1;
    final ChunkFrame empty;
    EmptyTemplate compressedAir;

    SkyChunkEncoder(ServerLevel level, Settings config) {
        this.level = level;
        for (var type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
            var id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
            byName.put(id.toString(), type);
            if (!id.getNamespace().equals("minecraft")) continue;
            String name = id.getPath();
            byName.put(name, type);
            if (strip(name, config.stripLogic(), config.stripFar())) skipped.add(type);
            if (NO_TAG.contains(name)) noTag.add(type);
        }
        min = level.getMinSectionY();
        count = level.getSectionsCount();
        threshold = level.getServer().getCompressionThreshold();
        hasSky = level.dimensionType().hasSkyLight();
        air = new LevelChunkSection(level.palettedContainerFactory());
        var biome = switch (level.getWorld().getEnvironment()) {
            case NETHER -> Biomes.NETHER_WASTES;
            case THE_END -> Biomes.THE_END;
            default -> Biomes.PLAINS;
        };
        var holder = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(biome);
        for (int i = 0; i < 64; i++) air.setNoiseBiome(i & 3, i >> 4, i >> 2 & 3, holder);
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
            if (type.equals(GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT)) packetId = id;
        });
        if (packetId < 0) throw new IllegalStateException("Chunk packet ID unavailable");
        var snapshot = new Snapshot(count);
        Arrays.fill(snapshot.sky, hasSky ? new DataLayer(FULL) : new DataLayer());
        Arrays.fill(snapshot.block, new DataLayer());
        empty = pack(0, 0, snapshot, true);
    }

    ChunkFrame legacyEmpty(int x, int z) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(legacyAir.clone()), level.registryAccess());
        try {
            buf.setInt(0, x).setInt(4, z);
            var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            packet.setReady(true);
            return new ChunkFrame(packet, empty.bytes(), empty.threshold(), null, ChunkFrame.AIR);
        } finally {
            buf.release();
        }
    }

    static boolean allAir(LevelChunk chunk) {
        for (var section : chunk.getSections()) if (!section.hasOnlyAir()) return false;
        return chunk.getBlockEntities().isEmpty();
    }

    static boolean strip(String name, boolean logic, boolean far) {
        return logic && LOGIC.contains(name) || far && FAR.contains(name);
    }

    private void add(Snapshot snap, BlockEntity entity) {
        var type = entity.getType();
        if (skipped.contains(type)) return;
        var tag = noTag.contains(type) ? null : entity.sanitizeSentNbt(entity.getUpdateTag(level.registryAccess()));
        snap.entities.add(new Entity(entity.getBlockPos().immutable(), type, tag == null || tag.isEmpty() ? null : tag.copy()));
    }

    Snapshot capture(LevelChunk chunk, int x, int z) {
        if (!chunk.isLightCorrect()) throw new IllegalStateException("Lighting pending");
        var snap = new Snapshot(count);
        for (int i = 0; i < count; i++) {
            var section = chunk.getSections()[i];
            if (!section.hasOnlyAir()) snap.sections[i] = section.copy();
        }
        chunk.getHeightmaps().forEach(e -> {
            if (keep(e.getKey())) snap.heights.put(e.getKey(), e.getValue().getRawData().clone());
        });
        for (var entity : chunk.getBlockEntities().values()) add(snap, entity);
        var light = level.getChunkSource().getLightEngine();
        for (int i = 0; i < count + 2; i++) {
            var pos = SectionPos.of(x, min + i - 1, z);
            if (hasSky) snap.sky[i] = copy(light.getLayerListener(LightLayer.SKY).getDataLayerData(pos));
            snap.block[i] = copy(light.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos));
        }
        return snap;
    }

    private static DataLayer copy(DataLayer data) { return data == null ? null : data.copy(); }

    private static boolean keep(Types type) { return type == Types.WORLD_SURFACE || type == Types.MOTION_BLOCKING; }

    ChunkFrame disk(int x, int z, CompoundTag tag) {
        int v = tag.getIntOr("DataVersion", -1);
        if (v < 0 || v > version) throw new IllegalArgumentException("Unsupported chunk data version " + v);
        if (v != version) tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag.copy());
        if (tag.getIntOr("xPos", Integer.MIN_VALUE) != x || tag.getIntOr("zPos", Integer.MIN_VALUE) != z)
            throw new IllegalArgumentException("Chunk coordinate mismatch");
        var data = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
        if (data == null || !data.chunkStatus().isOrAfter(ChunkStatus.LIGHT)) return null;
        boolean starlight = tag.contains(SaveUtil.STARLIGHT_VERSION_TAG);
        if (starlight) {
            int saved = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
            if (saved != lightVersion && !(saved == 10 && lightVersion == 11
                && data.chunkStatus() == ChunkStatus.FULL)) return null;
        } else if (!data.lightCorrect() && !tag.getBooleanOr("isLightOn", false)) return null;

        var snap = new Snapshot(count);
        boolean nonEmpty = false;
        for (var section : data.sectionData()) {
            int i = section.y() - min;
            if (i >= 0 && i < count && section.chunkSection() != null) {
                snap.sections[i] = section.chunkSection();
                nonEmpty |= !snap.sections[i].hasOnlyAir();
            }
            if (i < -1 || i > count) continue;
            if (starlight) {
                var state = (StarlightSectionData) (Object) section;
                if (hasSky) snap.sky[i + 1] = layer(section.skyLight(), state.starlight$getSkyLightState());
                snap.block[i + 1] = layer(section.blockLight(), state.starlight$getBlockLightState());
            } else {
                if (hasSky) snap.sky[i + 1] = section.skyLight();
                snap.block[i + 1] = section.blockLight();
            }
        }
        if (!nonEmpty && data.blockEntities().isEmpty()) return empty;
        data.heightmaps().forEach((type, heights) -> { if (keep(type)) snap.heights.put(type, heights); });
        for (var be : data.blockEntities()) {
            var type = byName.get(be.getStringOr("id", ""));
            if (type == null || skipped.contains(type)) continue;
            var pos = new BlockPos(be.getIntOr("x", Integer.MIN_VALUE), be.getIntOr("y", Integer.MIN_VALUE),
                be.getIntOr("z", Integer.MIN_VALUE));
            int i = (pos.getY() >> 4) - min;
            if (pos.getX() >> 4 != x || pos.getZ() >> 4 != z || i < 0 || i >= count || snap.sections[i] == null) continue;
            var state = snap.sections[i].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            if (!type.isValid(state)) continue;
            if (noTag.contains(type)) snap.entities.add(new Entity(pos, type, null));
            else {
                var entity = BlockEntity.loadStatic(pos, state, be, level.registryAccess());
                if (entity != null) add(snap, entity);
            }
        }
        return pack(x, z, snap, false);
    }

    static DataLayer layer(DataLayer data, int state) {
        if (state < 0) return data;
        try {
            return new SWMRNibbleArray(data == null ? null : data.getData(), state).toVanillaNibble();
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            return null;
        }
    }

    static List<byte[]> lights(DataLayer[] layers, BitSet mask, BitSet dark) {
        List<byte[]> result = new ArrayList<>();
        for (int i = 0; i < layers.length; i++) {
            var layer = layers[i];
            // Vanilla leaves both masks clear for missing layers.
            if (layer == null) continue;
            byte[] data = layer.isEmpty() ? null : layer.getData();
            if (data == null || Arrays.equals(data, ZERO)) dark.set(i);
            else {
                mask.set(i);
                result.add(data);
            }
        }
        return result;
    }

    private static final byte[] ZERO = new byte[2048];

    ChunkFrame pack(int x, int z, Snapshot snap, boolean template) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(65536, 2_000_000), level.registryAccess());
        try {
            buf.writeVarInt(packetId);
            int start = buf.writerIndex();
            buf.writeInt(x).writeInt(z);
            buf.writeVarInt(snap.heights.size());
            snap.heights.forEach((type, data) -> {
                Types.STREAM_CODEC.encode(buf, type);
                ByteBufCodecs.LONG_ARRAY.encode(buf, data);
            });
            int size = 0;
            for (int i = 0; i < count; i++) {
                if (snap.sections[i] == null) snap.sections[i] = air;
                size += snap.sections[i].getSerializedSize();
            }
            buf.writeVarInt(size);
            for (int i = 0; i < count; i++) snap.sections[i].write(buf, null, i);
            buf.writeVarInt(snap.entities.size());
            for (Entity e : snap.entities) {
                buf.writeByte((e.pos.getX() & 15) << 4 | (e.pos.getZ() & 15));
                buf.writeShort(e.pos.getY());
                entityCodec.encode(buf, e.type);
                ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(buf, Optional.ofNullable(e.tag));
            }
            BitSet sky = new BitSet(), block = new BitSet(), darkSky = new BitSet(), darkBlock = new BitSet();
            PacketAccess.light(buf, sky, block, darkSky, darkBlock, lights(snap.sky, sky, darkSky),
                lights(snap.block, block, darkBlock));
            int bytes = buf.writerIndex();
            if (template && threshold >= 0 && bytes >= threshold) compressedAir = new EmptyTemplate(buf, start);
            long fingerprint = template ? ChunkFrame.AIR : ChunkFrame.fingerprint(buf);
            byte[] compressed = template ? null : ChunkFrame.compress(buf, threshold);
            if (template && !PacketAccess.MODERN) {
                legacyAir = new byte[bytes - start];
                buf.getBytes(start, legacyAir);
            }
            buf.readerIndex(start);
            var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
            if (buf.isReadable()) throw new IllegalStateException("Trailing chunk data");
            packet.setReady(true);
            return new ChunkFrame(packet, bytes, threshold, compressed, fingerprint);
        } finally {
            buf.release();
        }
    }
}
