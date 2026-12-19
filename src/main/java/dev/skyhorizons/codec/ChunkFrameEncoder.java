package dev.skyhorizons.codec;

import com.mojang.serialization.Codec;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.nms.AntiXrayEngine;
import dev.skyhorizons.nms.NmsNbtReader;
import dev.skyhorizons.nms.NmsBridge;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chunk frame encoder: delegates NBT parsing to {@link NmsNbtReader}, BE stripping to {@link BlockEntityFilter},
 * compaction to {@link SectionCompactor}, and wire framing to {@link WireCompressor} & {@link PatchableTemplate}.
 */
public final class ChunkFrameEncoder {
    public static final class Snapshot {
        public final LevelChunkSection[] sections;
        public final Map<Heightmap.Types, long[]> heights = new EnumMap<>(Heightmap.Types.class);
        public final List<BlockEntityFilter.Entry> entities = new ArrayList<>();
        public final DataLayer[] sky, block;
        public boolean stripped, synthetic;
        public LevelChunkSection fastSection;
        public byte[] fastSectionBytes;

        public Snapshot(int sectionCount) {
            this.sections = new LevelChunkSection[sectionCount];
            this.sky = new DataLayer[sectionCount + 2];
            this.block = new DataLayer[sectionCount + 2];
        }

        public void reset() {
            Arrays.fill(sections, null);
            heights.clear();
            entities.clear();
            Arrays.fill(sky, null);
            Arrays.fill(block, null);
            stripped = synthetic = false;
            fastSection = null;
            fastSectionBytes = null;
        }
    }

    public record DiskResult(NmsNbtReader.DiskLightStatus status, ChunkFrame frame) {
        public static final DiskResult UNUSABLE = new DiskResult(NmsNbtReader.DiskLightStatus.UNUSABLE, null);
        public static final DiskResult NEEDS_RELIGHT = new DiskResult(NmsNbtReader.DiskLightStatus.NEEDS_RELIGHT, null);
        public static DiskResult ok(ChunkFrame frame) { return new DiskResult(NmsNbtReader.DiskLightStatus.OK, frame); }
    }

    private static final class LightScratch {
        final BitSet skyMask = new BitSet(), blockMask = new BitSet(), darkSky = new BitSet(), darkBlock = new BitSet();
        final ArrayList<byte[]> skyLayers = new ArrayList<>(32), blockLayers = new ArrayList<>(32);
        void reset() { skyMask.clear(); blockMask.clear(); darkSky.clear(); darkBlock.clear(); skyLayers.clear(); blockLayers.clear(); }
    }

    private static final byte[] ZERO_LIGHT = new byte[2048];
    private static final ScratchPool<LightScratch> LIGHT_SCRATCH = ScratchPool.of(LightScratch::new);
    private static final StreamCodec<RegistryFriendlyByteBuf, BlockEntityType<?>> ENTITY_CODEC =
        ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE);
    private static final int[] PACKET_IDS = resolvePacketIds();
    private static final int PACKET_ID = PACKET_IDS[0], FORGET_PACKET_ID = PACKET_IDS[1];

    private final ServerLevel level;
    private final int minSectionY, sectionCount, threshold, chunkCompressionLevel, syntheticCompressionLevel, templateCompressionLevel;
    private final int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
    private final boolean hasSky, preferDirectFrames;
    private final PalettedContainerFactory containerFactory;
    private final Codec<PalettedContainer<BlockState>> blockStatesCodec;
    private final Codec<PalettedContainer<Holder<Biome>>> biomesCodec;
    private final Registry<Biome> biomeRegistry;
    private final ConcurrentHashMap<String, Holder<Biome>> biomeCache = new ConcurrentHashMap<>(64);
    private final BlockEntityFilter beFilter;
    private final AntiXrayEngine antiXray;
    private final ScratchPool<Snapshot> diskSnapshots;
    private final LevelChunkSection airSection;
    private final byte[] airSectionBytes;
    public final byte[] forgetPrefix, forgetFramedPrefix;
    public final ChunkFrame emptyFrame;

    public ChunkFrameEncoder(ServerLevel level, PluginConfig config) {
        this.level = level;
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.diskSnapshots = ScratchPool.of(() -> new Snapshot(sectionCount));
        this.hasSky = level.dimensionType().hasSkyLight();
        this.threshold = NmsBridge.INSTANCE.compressionThreshold();
        this.preferDirectFrames = this.threshold < 0 || !NmsBridge.INSTANCE.usesEncryption();
        this.chunkCompressionLevel = config.resolveChunkCompressionLevel(NmsBridge.INSTANCE.paperCompressionLevel());
        this.syntheticCompressionLevel = chunkCompressionLevel == 0 ? 0 : 1;
        this.templateCompressionLevel = config.templateCompressionLevel();
        this.containerFactory = level.palettedContainerFactory();
        this.blockStatesCodec = containerFactory.blockStatesContainerCodec();
        this.biomesCodec = containerFactory.biomeContainerRWCodec();
        this.biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        this.beFilter = new BlockEntityFilter(level.registryAccess(), config.strip());
        this.antiXray = AntiXrayEngine.fromLevel(level);
        var biome = switch (level.getWorld().getEnvironment()) {
            case NETHER -> Biomes.NETHER_WASTES;
            case THE_END -> Biomes.THE_END;
            default -> Biomes.PLAINS;
        };
        var holder = biomeRegistry.getOrThrow(biome);
        this.airSection = new LevelChunkSection(
            containerFactory.createForBlockStates(),
            new PalettedContainer<>(holder, containerFactory.biomeStrategy())
        );
        this.airSectionBytes = preEncodeSection(airSection);
        if (FORGET_PACKET_ID >= 0 && (threshold < 0 || threshold > 16)) {
            var tmp = Unpooled.buffer(6);
            try {
                if (threshold >= 0) VarInt.write(tmp, 0);
                VarInt.write(tmp, FORGET_PACKET_ID);
                byte[] prefix = new byte[tmp.readableBytes()];
                tmp.readBytes(prefix);
                this.forgetPrefix = prefix;
                this.forgetFramedPrefix = WireCompressor.prependLength(prefix, prefix.length + 8);
            } finally {
                tmp.release();
            }
        } else {
            this.forgetPrefix = this.forgetFramedPrefix = null;
        }
        this.emptyFrame = buildEmptyTemplate();
    }

    private static int[] resolvePacketIds() {
        var ids = new int[]{-1, -1};
        GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, packetId) -> {
            if (type.flow() == PacketFlow.CLIENTBOUND) {
                if (type.equals(GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT)) ids[0] = packetId;
                else if (type.equals(GamePacketTypes.CLIENTBOUND_FORGET_LEVEL_CHUNK)) ids[1] = packetId;
            }
        });
        if (ids[0] < 0) throw new IllegalStateException("Cannot resolve ClientboundLevelChunkWithLightPacket ID");
        return ids;
    }

    public boolean preferDirectFrames() { return preferDirectFrames; }
    public int packetId() { return PACKET_ID; }
    public int syntheticCompressionLevel() { return syntheticCompressionLevel; }
    public byte[] airSectionBytes() { return airSectionBytes; }
    public int threshold() { return threshold; }
    public boolean hasAntiXray() { return antiXray != null; }
    public RegistryAccess registryAccess() { return level.registryAccess(); }

    private ChunkFrame buildEmptyTemplate() {
        Snapshot snap = new Snapshot(sectionCount);
        if (threshold < 0) {
            snap.heights.put(Heightmap.Types.WORLD_SURFACE, emptyHeightmapArray());
            return compileTemplate(snap, ChunkFrame.AIR, true, true);
        }
        ChunkFrame candidate = compileTemplate(snap, ChunkFrame.AIR, true, true);
        if (candidate.bytes() >= threshold) return candidate;

        long[] heightmap = emptyHeightmapArray();
        for (Heightmap.Types type : Heightmap.Types.values()) {
            if (!type.sendToClient()) continue;
            snap.heights.put(type, heightmap);
            candidate = compileTemplate(snap, ChunkFrame.AIR, true, true);
            if (candidate.bytes() >= threshold) return candidate;
        }
        snap.heights.clear();
        return compileTemplate(snap, ChunkFrame.AIR, true, true);
    }

    private long[] emptyHeightmapArray() {
        int heightBits = Mth.ceillog2(level.getHeight() + 1);
        int valuesPerLong = 64 / heightBits;
        return new long[(256 + valuesPerLong - 1) / valuesPerLong];
    }

    public static boolean allAir(ChunkAccess chunk) {
        for (LevelChunkSection s : chunk.getSections()) if (s != null && !s.hasOnlyAir()) return false;
        if (chunk instanceof LevelChunk lc) return lc.getBlockEntities().isEmpty();
        if (chunk instanceof ProtoChunk pc) return pc.getBlockEntities().isEmpty() && pc.getBlockEntityNbts().isEmpty();
        return chunk.getBlockEntitiesPos().isEmpty();
    }

    public Snapshot captureLive(ChunkAccess chunk, int x, int z) {
        if (!chunk.isLightCorrect()) throw new IllegalStateException("Lighting pending");
        Snapshot snap = new Snapshot(sectionCount);
        LevelChunkSection[] sections = chunk.getSections();
        for (int i = 0; i < sectionCount && i < sections.length; i++) {
            LevelChunkSection s = sections[i];
            snap.sections[i] = (s == null || s.hasOnlyAir()) ? airSection : s.copy();
        }
        for (var entry : chunk.getHeightmaps()) {
            Heightmap.Types type = entry.getKey();
            if (type == Heightmap.Types.WORLD_SURFACE || type == Heightmap.Types.MOTION_BLOCKING) {
                snap.heights.put(type, entry.getValue().getRawData().clone());
            }
        }
        if (chunk instanceof LevelChunk lc) {
            for (BlockEntity be : lc.getBlockEntities().values()) {
                if (beFilter.addLive(snap.entities, be)) snap.stripped = true;
            }
        } else if (chunk instanceof ProtoChunk pc) {
            for (BlockEntity be : pc.getBlockEntities().values()) {
                if (beFilter.addLive(snap.entities, be)) snap.stripped = true;
            }
            if (!pc.getBlockEntityNbts().isEmpty()) {
                for (var entry : pc.getBlockEntityNbts().entrySet()) {
                    BlockPos pos = entry.getKey().immutable();
                    int si = (pos.getY() >> 4) - minSectionY;
                    if ((pos.getX() >> 4) != x || (pos.getZ() >> 4) != z
                        || si < 0 || si >= sectionCount || snap.sections[si] == null) continue;
                    BlockState state = snap.sections[si].getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
                    if (beFilter.addFromNbt(snap.entities, pos, state, entry.getValue())) snap.stripped = true;
                }
            }
        }
        var skyNibbles = NmsBridge.INSTANCE.skyNibbles(chunk);
        var blockNibbles = NmsBridge.INSTANCE.blockNibbles(chunk);
        for (int i = 0; i < sectionCount + 2; i++) {
            if (hasSky && skyNibbles != null && i < skyNibbles.length)
                snap.sky[i] = NmsBridge.INSTANCE.toVanillaNibbleFast(skyNibbles[i]);
            if (blockNibbles != null && i < blockNibbles.length)
                snap.block[i] = NmsBridge.INSTANCE.toVanillaNibbleFast(blockNibbles[i]);
        }
        return snap;
    }

    public DiskResult encodeDisk(int x, int z, CompoundTag tag) {
        if (tag == null) return DiskResult.UNUSABLE;
        int v = tag.getIntOr("DataVersion", -1);
        if (v < 0 || v > dataVersion) return DiskResult.UNUSABLE;
        if (v != dataVersion) tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag.copy());
        if (!NmsNbtReader.hasMatchingCoords(tag, x, z)) return DiskResult.UNUSABLE;
        var status = NmsNbtReader.classifyDiskLight(tag, NmsBridge.INSTANCE.starlightLightVersion());
        if (status != NmsNbtReader.DiskLightStatus.OK) {
            return status == NmsNbtReader.DiskLightStatus.NEEDS_RELIGHT ? DiskResult.NEEDS_RELIGHT : DiskResult.UNUSABLE;
        }
        Snapshot snap = diskSnapshots.get();
        snap.reset();
        try {
            boolean starlight = NmsBridge.INSTANCE.hasStarlightVersionTag(tag);
            boolean nonEmpty = NmsNbtReader.extractSections(
                tag, snap.sections, snap.sky, snap.block, starlight,
                minSectionY, sectionCount, hasSky,
                containerFactory, blockStatesCodec, biomesCodec, biomeRegistry, biomeCache);
            ListTag bes = tag.getListOrEmpty("block_entities");
            if (!nonEmpty && bes.isEmpty()) return DiskResult.ok(emptyFrame);
            NmsNbtReader.extractHeightmaps(tag, snap.heights);
            for (int i = 0, n = bes.size(); i < n; i++) {
                var opt = bes.getCompound(i);
                if (opt.isEmpty()) continue;
                CompoundTag be = opt.get();
                int bx = be.getIntOr("x", Integer.MIN_VALUE);
                int by = be.getIntOr("y", Integer.MIN_VALUE);
                int bz = be.getIntOr("z", Integer.MIN_VALUE);
                if ((bx >> 4) != x || (bz >> 4) != z) continue;
                int si = (by >> 4) - minSectionY;
                if (si < 0 || si >= sectionCount || snap.sections[si] == null) continue;
                if (beFilter.addFromNbt(snap.entities, new BlockPos(bx, by, bz),
                    snap.sections[si].getBlockState(bx & 15, by & 15, bz & 15), be)) {
                    snap.stripped = true;
                }
            }
            return DiskResult.ok(pack(x, z, snap));
        } finally {
            snap.reset();
        }
    }

    public byte[] preEncodeSection(LevelChunkSection section) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(section.getSerializedSize()), level.registryAccess());
        try {
            section.write(buf, null, 0);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } finally {
            buf.release();
        }
    }

    public ChunkFrame compileSyntheticTemplate(Snapshot snap) {
        snap.stripped = snap.synthetic = true;
        return compileTemplate(snap, ChunkFrame.SYNTHETIC_TEMPLATE, false, false);
    }

    private ChunkFrame compileTemplate(Snapshot snap, long fingerprint, boolean exact, boolean decodePacket) {
        var buf = new RegistryFriendlyByteBuf(Unpooled.buffer(16384), level.registryAccess());
        try {
            int start = writeSnapshotBody(buf, 0, 0, snap);
            PatchableTemplate tpl = buildTemplate(buf, start, templateCompressionLevel);
            ClientboundLevelChunkWithLightPacket packet = null;
            if (decodePacket) {
                buf.readerIndex(start);
                packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buf);
                if (buf.isReadable()) throw new IllegalStateException("Trailing chunk data");
                packet.setReady(true);
            }
            return ChunkFrame.ofTemplate(packet, tpl, threshold, fingerprint, exact);
        } finally {
            buf.release();
        }
    }

    private PatchableTemplate buildTemplate(RegistryFriendlyByteBuf buf, int start, int compLevel) {
        if (threshold < 0) return PatchableTemplate.raw(buf, start);
        return buf.writerIndex() >= threshold ? PatchableTemplate.compressed(buf, start, compLevel) : PatchableTemplate.uncompressed(buf, start);
    }

    public ChunkFrame packSynthetic(int x, int z, Snapshot snap) {
        snap.stripped = snap.synthetic = true;
        return pack(x, z, snap);
    }

    public ChunkFrame packLive(int x, int z, Snapshot snap) { return pack(x, z, snap); }

    private int writeSnapshotBody(RegistryFriendlyByteBuf buf, int x, int z, Snapshot snap) {
        buf.writeVarInt(PACKET_ID);
        int start = buf.writerIndex();
        buf.writeInt(x).writeInt(z);
        buf.writeVarInt(snap.heights.size());
        for (var entry : snap.heights.entrySet()) {
            Heightmap.Types.STREAM_CODEC.encode(buf, entry.getKey());
            ByteBufCodecs.LONG_ARRAY.encode(buf, entry.getValue());
        }
        LevelChunkSection fastSec = snap.fastSection;
        byte[] fastBytes = snap.fastSectionBytes;
        boolean compactReal = !snap.synthetic;
        int size = 0;
        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection s = snap.sections[i];
            if (s == null || s == airSection) {
                snap.sections[i] = airSection;
                size += airSectionBytes.length;
            } else if (s == fastSec) {
                size += fastBytes.length;
            } else {
                if (compactReal && SectionCompactor.compactAndObfuscate(s, minSectionY + i, antiXray)) snap.stripped = true;
                size += s.getSerializedSize();
            }
        }
        buf.writeVarInt(size);
        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection s = snap.sections[i];
            if (s == airSection) buf.writeBytes(airSectionBytes);
            else if (s == fastSec) buf.writeBytes(fastBytes);
            else s.write(buf, null, i);
        }
        int entityCount = snap.entities.size();
        buf.writeVarInt(entityCount);
        for (int i = 0; i < entityCount; i++) {
            var e = snap.entities.get(i);
            buf.writeByte((e.pos().getX() & 15) << 4 | (e.pos().getZ() & 15));
            buf.writeShort(e.pos().getY());
            ENTITY_CODEC.encode(buf, e.type());
            CompoundTag nbt = e.tag();
            ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(buf, Optional.ofNullable(nbt == null || nbt.isEmpty() ? null : nbt));
        }
        LightScratch ls = LIGHT_SCRATCH.get();
        ls.reset();
        NmsBridge.INSTANCE.writeLight(buf, ls.skyMask, ls.blockMask, ls.darkSky, ls.darkBlock,
            packLightLayers(snap.sky, ls.skyMask, ls.darkSky, ls.skyLayers, snap.synthetic),
            packLightLayers(snap.block, ls.blockMask, ls.darkBlock, ls.blockLayers, snap.synthetic));
        return start;
    }

    private static List<byte[]> packLightLayers(DataLayer[] layers, BitSet mask, BitSet dark, ArrayList<byte[]> out, boolean skipZero) {
        for (int i = 0; i < layers.length; i++) {
            DataLayer layer = layers[i];
            if (layer == null) continue;
            byte[] data = layer.isEmpty() ? null : layer.getData();
            if (data == null || (!skipZero && Arrays.equals(data, ZERO_LIGHT))) dark.set(i);
            else { mask.set(i); out.add(data); }
        }
        return out;
    }

    public ChunkFrame finalizeSyntheticWire(RegistryFriendlyByteBuf buf, int idLength) {
        int bytes = buf.writerIndex();
        int compLevel = syntheticCompressionLevel;
        if (preferDirectFrames) {
            return ChunkFrame.ofDirect(bytes, threshold, idLength,
                WireCompressor.encodeWireDirect(buf, threshold, compLevel), ChunkFrame.SYNTHETIC, false);
        }
        byte[] wire = WireCompressor.encodeWire(buf, threshold, compLevel);
        return new ChunkFrame(null, bytes, threshold, idLength, wire, ChunkFrame.SYNTHETIC, false);
    }

    private ChunkFrame pack(int x, int z, Snapshot snap) {
        int compLevel = snap.synthetic ? syntheticCompressionLevel : chunkCompressionLevel;
        var buf = new RegistryFriendlyByteBuf(
            WireCompressor.allocateEncodeBuffer(65536, 2_000_000, threshold, compLevel),
            level.registryAccess());
        try {
            int start = writeSnapshotBody(buf, x, z, snap);
            int bytes = buf.writerIndex();
            long fingerprint = snap.synthetic ? ChunkFrame.SYNTHETIC : WireCompressor.fingerprint(buf);
            if (preferDirectFrames) {
                return ChunkFrame.ofDirect(bytes, threshold, start,
                    WireCompressor.encodeWireDirect(buf, threshold, compLevel), fingerprint, !snap.stripped);
            }
            byte[] wire = WireCompressor.encodeWire(buf, threshold, compLevel);
            return new ChunkFrame(null, bytes, threshold, start, wire, fingerprint, !snap.stripped);
        } finally {
            buf.release();
        }
    }
}
