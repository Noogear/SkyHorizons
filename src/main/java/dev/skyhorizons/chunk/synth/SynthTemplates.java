package dev.skyhorizons.chunk.synth;

import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.SkyChunkEncoder;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared immutable section, biome container, and pre-baked wire template cache for synthetic chunks.
 */
final class SynthTemplates {
    static final int DEEP_OCEAN_DEPTH = 14;

    private final ServerLevel level;
    private final SkyChunkEncoder encoder;
    private final PalettedContainerFactory containerFactory;
    private final WorldModel model;
    private final int minY;
    private final int minSectionY;
    private final int sectionCount;
    private final int seaLevel;
    private final int heightBits;

    final LevelChunkSection solidStoneSection;
    final byte[] solidStoneBytes;

    private final ConcurrentHashMap<Biome, PalettedContainer<Holder<Biome>>> singleBiomeContainers = new ConcurrentHashMap<>(16);

    private final PalettedContainer<BlockState> solidWaterStates;
    private final PalettedContainer<BlockState> deepOceanTopStates;
    private final PalettedContainer<BlockState> deepOceanBedStates;
    private final int deepOceanBedSec;
    private final int deepOceanTopSec;
    private final long[] deepOceanHeightmap;
    private final DataLayer[] deepOceanSkyLight;
    private final ConcurrentHashMap<Biome, LevelChunkSection[]> deepOceanByBiome;
    private final ConcurrentHashMap<Biome, ChunkFrame.EmptyTemplate> deepOceanTemplates;

    private ChunkFrame.EmptyTemplate flatWireTemplate;

    SynthTemplates(
        ServerLevel level,
        SkyChunkEncoder encoder,
        WorldModel model,
        LevelChunkSection solidStoneSection,
        byte[] solidStoneBytes,
        SyntheticLighting lighting
    ) {
        this.level = level;
        this.encoder = encoder;
        this.containerFactory = level.palettedContainerFactory();
        this.model = model;
        this.minY = model.minY();
        this.minSectionY = level.getMinSectionY();
        this.sectionCount = level.getSectionsCount();
        this.seaLevel = model.seaLevel();
        this.heightBits = Mth.ceillog2(model.worldHeight() + 1);
        this.solidStoneSection = solidStoneSection;
        this.solidStoneBytes = solidStoneBytes;

        if (model.allowDeepFluidTemplate()) {
            this.solidWaterStates = new PalettedContainer<>(Blocks.WATER.defaultBlockState(), containerFactory.blockStatesStrategy());
            this.deepOceanTopStates = buildDeepOceanTopStates();
            this.deepOceanBedStates = buildDeepOceanBedStates();
            this.deepOceanBedSec = ((seaLevel - DEEP_OCEAN_DEPTH) >> 4) - minSectionY;
            this.deepOceanTopSec = ((seaLevel - 1) >> 4) - minSectionY;
            this.deepOceanByBiome = new ConcurrentHashMap<>(8);
            this.deepOceanTemplates = new ConcurrentHashMap<>(8);

            int[] oceanSurface = new int[256];
            Arrays.fill(oceanSurface, seaLevel);
            this.deepOceanHeightmap = packHeightmap(oceanSurface);
            if (model.hasSky()) {
                LevelChunkSection[] defaultOceanStack = buildDeepOceanStack(singleBiomeContainerFor(model.fallbackBiome()));
                SkyChunkEncoder.Snapshot tmp = new SkyChunkEncoder.Snapshot(sectionCount);
                lighting.fillSkyLight(tmp, oceanSurface, seaLevel, seaLevel, defaultOceanStack);
                this.deepOceanSkyLight = tmp.sky;
            } else {
                this.deepOceanSkyLight = null;
            }
        } else {
            this.solidWaterStates = null;
            this.deepOceanTopStates = null;
            this.deepOceanBedStates = null;
            this.deepOceanBedSec = 0;
            this.deepOceanTopSec = 0;
            this.deepOceanHeightmap = null;
            this.deepOceanSkyLight = null;
            this.deepOceanByBiome = null;
            this.deepOceanTemplates = null;
        }
    }

    void bakeFlatTemplate(FlatLevelSource flat, List<BlockState> layers, int topNonAir, SyntheticLighting lighting) {
        ProtoChunk proto = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, level, containerFactory, null);
        PalettedContainer<Holder<Biome>> sharedBiome = singleBiomeContainerFor(flat.settings().getBiome());
        LevelChunkSection[] sections = proto.getSections();
        for (int si = 0; si < sectionCount; si++) {
            sections[si] = new LevelChunkSection(containerFactory.createForBlockStates(), sharedBiome);
        }
        int limit = Math.min(topNonAir + 1, level.getHeight());
        for (int offset = 0; offset < limit; offset++) {
            BlockState state = layers.get(offset);
            if (state == null || state.isAir()) continue;
            int y = minY + offset;
            LevelChunkSection sec = sections[(y >> 4) - minSectionY];
            int ly = y & 15;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    sec.setBlockState(x, ly, z, state, false);
                }
            }
        }
        LevelChunkSection[] outSections = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            if (!sections[i].hasOnlyAir()) outSections[i] = sections[i];
        }
        Heightmap.primeHeightmaps(proto, Set.of(Heightmap.Types.WORLD_SURFACE));
        Heightmap ws = proto.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE);
        int[] surface = new int[256];
        int minS = Integer.MAX_VALUE, maxS = Integer.MIN_VALUE;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int sy = ws.getFirstAvailable(x, z);
                surface[(z << 4) | x] = sy;
                if (sy < minS) minS = sy;
                if (sy > maxS) maxS = sy;
            }
        }
        SkyChunkEncoder.Snapshot tmp = new SkyChunkEncoder.Snapshot(sectionCount);
        if (model.hasSky()) {
            lighting.fillSkyLight(tmp, surface, minS, maxS, outSections);
        }
        System.arraycopy(outSections, 0, tmp.sections, 0, sectionCount);
        tmp.heights.put(Heightmap.Types.WORLD_SURFACE, ws.getRawData().clone());
        this.flatWireTemplate = encoder.compileSyntheticTemplate(tmp);
    }

    boolean hasDeepOceanTemplate() {
        return deepOceanTopStates != null;
    }

    ChunkFrame instantiateFlat(int cx, int cz) {
        return encoder.instantiateSyntheticTemplate(flatWireTemplate, cx, cz);
    }

    ChunkFrame instantiateDeepOcean(int cx, int cz, Holder<Biome>[] biomes4x4, Holder<Biome>[] uniqueBiomes, int uniqueCount) {
        if (uniqueCount == 1) {
            return encoder.instantiateSyntheticTemplate(deepOceanTemplateFor(uniqueBiomes[0]), cx, cz);
        }
        SkyChunkEncoder.Snapshot oceanSnap = buildDeepOceanFast(biomes4x4, uniqueBiomes, uniqueCount);
        oceanSnap.fastSection = solidStoneSection;
        oceanSnap.fastSectionBytes = solidStoneBytes;
        return encoder.packSynthetic(cx, cz, oceanSnap);
    }

    PalettedContainer<Holder<Biome>> singleBiomeContainerFor(Holder<Biome> biome) {
        return singleBiomeContainers.computeIfAbsent(
            biome.value(), k -> new PalettedContainer<>(biome, containerFactory.biomeStrategy())
        );
    }

    PalettedContainer<Holder<Biome>> buildProjectedBiomeContainer(Holder<Biome>[] biomes4x4) {
        PalettedContainer<Holder<Biome>> biomes = new PalettedContainer<>(biomes4x4[0], containerFactory.biomeStrategy());
        for (int qz = 0; qz < 4; qz++) {
            int row = qz << 2;
            for (int qx = 0; qx < 4; qx++) {
                Holder<Biome> h = biomes4x4[row | qx];
                biomes.getAndSetUnchecked(qx, 0, qz, h);
                biomes.getAndSetUnchecked(qx, 1, qz, h);
                biomes.getAndSetUnchecked(qx, 2, qz, h);
                biomes.getAndSetUnchecked(qx, 3, qz, h);
            }
        }
        return biomes;
    }

    private long[] packHeightmap(int[] surface) {
        SimpleBitStorage storage = new SimpleBitStorage(heightBits, 256);
        int maxVal = level.getHeight();
        for (int i = 0; i < 256; i++) {
            int rel = surface[i] - minY;
            if (rel < 0) rel = 0;
            else if (rel > maxVal) rel = maxVal;
            storage.set(i, rel);
        }
        return storage.getRaw();
    }

    private SkyChunkEncoder.Snapshot buildDeepOceanFast(
        Holder<Biome>[] biomes4x4, Holder<Biome>[] uniqueBiomes, int uniqueCount
    ) {
        SkyChunkEncoder.Snapshot snap = new SkyChunkEncoder.Snapshot(sectionCount);
        LevelChunkSection[] stack = uniqueCount == 1
            ? deepOceanByBiome.computeIfAbsent(uniqueBiomes[0].value(), b -> buildDeepOceanStack(singleBiomeContainerFor(uniqueBiomes[0])))
            : buildDeepOceanStack(buildProjectedBiomeContainer(biomes4x4));
        System.arraycopy(stack, 0, snap.sections, 0, sectionCount);
        snap.heights.put(Heightmap.Types.WORLD_SURFACE, deepOceanHeightmap);
        if (deepOceanSkyLight != null) {
            System.arraycopy(deepOceanSkyLight, 0, snap.sky, 0, snap.sky.length);
        }
        return snap;
    }

    private ChunkFrame.EmptyTemplate deepOceanTemplateFor(Holder<Biome> single) {
        return deepOceanTemplates.computeIfAbsent(single.value(), b -> {
            SkyChunkEncoder.Snapshot snap = new SkyChunkEncoder.Snapshot(sectionCount);
            LevelChunkSection[] stack = deepOceanByBiome.computeIfAbsent(
                single.value(), k -> buildDeepOceanStack(singleBiomeContainerFor(single))
            );
            System.arraycopy(stack, 0, snap.sections, 0, sectionCount);
            snap.fastSection = solidStoneSection;
            snap.fastSectionBytes = solidStoneBytes;
            snap.heights.put(Heightmap.Types.WORLD_SURFACE, deepOceanHeightmap);
            if (deepOceanSkyLight != null) {
                System.arraycopy(deepOceanSkyLight, 0, snap.sky, 0, snap.sky.length);
            }
            return encoder.compileSyntheticTemplate(snap);
        });
    }

    private PalettedContainer<BlockState> buildDeepOceanTopStates() {
        int topLocalY = (seaLevel - 1) & 15;
        PalettedContainer<BlockState> blocks = containerFactory.createForBlockStates();
        BlockState water = Blocks.WATER.defaultBlockState();
        for (int y = 0; y <= topLocalY; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks.getAndSetUnchecked(x, y, z, water);
                }
            }
        }
        return blocks;
    }

    private PalettedContainer<BlockState> buildDeepOceanBedStates() {
        int bedLocalY = (seaLevel - DEEP_OCEAN_DEPTH) & 15;
        PalettedContainer<BlockState> blocks = containerFactory.createForBlockStates();
        BlockState gravel = Blocks.GRAVEL.defaultBlockState();
        BlockState stone = model.defaultBlock();
        BlockState water = Blocks.WATER.defaultBlockState();
        for (int y = 0; y < 16; y++) {
            BlockState state = y < bedLocalY ? stone : (y == bedLocalY ? gravel : water);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    blocks.getAndSetUnchecked(x, y, z, state);
                }
            }
        }
        return blocks;
    }

    private LevelChunkSection[] buildDeepOceanStack(PalettedContainer<Holder<Biome>> biomes) {
        LevelChunkSection[] sections = new LevelChunkSection[sectionCount];
        for (int si = 0; si < sectionCount; si++) {
            if (si < deepOceanBedSec) {
                sections[si] = solidStoneSection;
            } else if (si == deepOceanBedSec) {
                LevelChunkSection sec = new LevelChunkSection(deepOceanBedStates, biomes);
                sec.recalcBlockCounts();
                sections[si] = sec;
            } else if (si < deepOceanTopSec) {
                LevelChunkSection sec = new LevelChunkSection(solidWaterStates, biomes);
                sec.recalcBlockCounts();
                sections[si] = sec;
            } else if (si == deepOceanTopSec) {
                LevelChunkSection sec = new LevelChunkSection(deepOceanTopStates, biomes);
                sec.recalcBlockCounts();
                sections[si] = sec;
            }
        }
        return sections;
    }
}
