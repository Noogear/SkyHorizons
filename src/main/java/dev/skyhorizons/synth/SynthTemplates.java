package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.IsolatedGenWorld;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared immutable section, biome container, and pre-baked flat template cache for synthetic chunks.
 */
final class SynthTemplates {
    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final WorldTopology topology;
    private final int minY, minSectionY, sectionCount, seaLevel, heightBits;

    final LevelChunkSection solidStoneSection;
    final byte[] solidStoneBytes;

    private final ConcurrentHashMap<Biome, PalettedContainer<Holder<Biome>>> singleBiomeContainers = new ConcurrentHashMap<>(16);
    private ChunkFrame flatFrame;
    private CompletableFuture<ChunkFrame> flatFuture;
    private List<BlockState> flatLayers;
    private int flatTopNonAir;
    private PalettedContainer<Holder<Biome>> flatSharedBiome;

    SynthTemplates(ServerLevel level, ChunkFrameEncoder encoder, WorldTopology topology,
                   LevelChunkSection solidStoneSection, byte[] solidStoneBytes) {
        this.level = level;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.topology = topology;
        this.minY = topology.minY();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = topology.seaLevel();
        this.heightBits = Mth.ceillog2(topology.worldHeight() + 1);
        this.solidStoneSection = solidStoneSection;
        this.solidStoneBytes = solidStoneBytes;
    }

    void bakeFlatTemplate(FlatLevelSource flat, List<BlockState> layers, int topNonAir, SyntheticLighting lighting) {
        this.flatLayers = List.copyOf(layers);
        this.flatTopNonAir = topNonAir;
        this.flatSharedBiome = singleBiomeContainerFor(flat.settings().getBiome());
        ProtoChunk proto = buildFlatProto(0, 0);
        ChunkFrameEncoder.Snapshot tmp = snapshotFromProto(proto, 0, 0, lighting, SynthScratch.POOL.get(), false);
        this.flatFrame = encoder.compileSyntheticTemplate(tmp);
        this.flatFuture = CompletableFuture.completedFuture(this.flatFrame);
    }

    private ProtoChunk buildFlatProto(int cx, int cz) {
        ProtoChunk proto = new ProtoChunk(new ChunkPos(cx, cz), UpgradeData.EMPTY, level, containerFactory, null);
        LevelChunkSection[] sections = proto.getSections();
        for (int si = 0; si < sectionCount; si++) sections[si] = new LevelChunkSection(containerFactory.createForBlockStates(), flatSharedBiome);
        for (int offset = 0, limit = Math.min(flatTopNonAir + 1, level.getHeight()); offset < limit; offset++) {
            BlockState state = flatLayers.get(offset);
            if (state == null || state.isAir()) continue;
            int y = minY + offset, ly = y & 15;
            LevelChunkSection sec = sections[(y >> 4) - minSectionY];
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) sec.setBlockState(x, ly, z, state, false);
        }
        return proto;
    }

    static void copyNonEmptySections(LevelChunkSection[] src, LevelChunkSection[] dst, int sectionCount) {
        for (int i = 0; i < sectionCount; i++) {
            LevelChunkSection sec = src[i];
            dst[i] = (sec != null && !sec.hasOnlyAir()) ? sec : null;
        }
    }

    static long extractSurfaceFromProto(ProtoChunk proto, int[] surface) {
        Heightmap.primeHeightmaps(proto, Set.of(Heightmap.Types.WORLD_SURFACE));
        Heightmap ws = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE;
        for (int z = 0; z < 16; z++) {
            int zRow = z << 4;
            for (int x = 0; x < 16; x++) {
                int sy = ws.getFirstAvailable(x, z);
                surface[zRow | x] = sy;
                if (sy < minS) minS = sy;
                if (sy > maxS) maxS = sy;
            }
        }
        return (((long) minS) << 32) | (maxS & 0xFFFFFFFFL);
    }

    private ChunkFrameEncoder.Snapshot snapshotFromProto(
        ProtoChunk proto, int cx, int cz, SyntheticLighting lighting, SynthScratch sc, boolean includeBlockLight
    ) {
        ChunkFrameEncoder.Snapshot tmp = sc.borrowSnapshot(sectionCount);
        copyNonEmptySections(proto.getSections(), tmp.sections, sectionCount);
        long minMax = extractSurfaceFromProto(proto, sc.surface);
        int minS = (int) (minMax >>> 32), maxS = (int) minMax;
        if (topology.hasSky()) {
            lighting.fillSkyLight(tmp, sc.surface, minS, maxS, tmp.sections, sc);
        }
        if (includeBlockLight) {
            try {
                lighting.fillBlockLight(cx, cz, tmp, sc);
            } finally {
                sc.clearNeighbors();
            }
        }
        tmp.heights.put(Heightmap.Types.WORLD_SURFACE, sc.packHeightmapPooled(sc.surface, minY, level.getHeight(), heightBits));
        return tmp;
    }

    boolean overlayStructuresOnProto(
        ProtoChunk proto, int cx, int cz, List<StructureStart> starts, StructureIndex structures
    ) {
        IsolatedGenWorld singleLevel = NmsBridge.INSTANCE.createIsolatedGenWorld(level, proto, cx, cz, seaLevel, topology.belowBandFiller(), null);
        return structures.placeStructures(proto, singleLevel, cx, cz, starts, structures.managerFor(starts));
    }

    ChunkFrame synthesizeFlatWithStructures(int cx, int cz, List<StructureStart> starts, StructureIndex structures, SyntheticLighting lighting) {
        ProtoChunk proto = buildFlatProto(cx, cz);
        if (!overlayStructuresOnProto(proto, cx, cz, starts, structures)) {
            return flatFrame;
        }
        return encoder.packSynthetic(cx, cz, snapshotFromProto(proto, cx, cz, lighting, SynthScratch.POOL.get(), true));
    }

    ChunkFrame flatFrame() { return flatFrame; }
    CompletableFuture<ChunkFrame> flatFrameFuture() { return flatFuture; }

    PalettedContainer<Holder<Biome>> singleBiomeContainerFor(Holder<Biome> biome) {
        return singleBiomeContainers.computeIfAbsent(biome.value(), k -> new PalettedContainer<>(biome, containerFactory.biomeStrategy()));
    }

    PalettedContainer<Holder<Biome>> buildProjectedBiomeContainer(Holder<Biome>[] biomes4x4) {
        PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(biomes4x4[0], containerFactory.biomeStrategy());
        for (int qz = 0; qz < 4; qz++) {
            for (int qx = 0; qx < 4; qx++) {
                Holder<Biome> h = biomes4x4[(qz << 2) | qx];
                for (int qy = 0; qy < 4; qy++) biomes.getAndSetUnchecked(qx, qy, qz, h);
            }
        }
        return biomes;
    }
}
