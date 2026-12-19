package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.ticks.ProtoChunkTicks;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Native Paper API off-screen 3D synthesizer for custom Bukkit {@link ChunkGenerator} plugins
 * (VoidGen, SkyGrid, PlotSquared, TerraformGenerator, custom islands, etc.).
 * Invokes the plugin's own {@code generateNoise/Surface/Bedrock} into a detached {@link ProtoChunk}
 * with per-call RNG isolation and an automatic fault-isolation circuit breaker.
 */
final class CustomBukkitPipeline {
    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final ChunkGenerator bukkitGen;
    private final BiomeProvider biomeProvider;
    private final WorldInfo worldInfo;
    private final NmsBridge.QuartBiomeLookup fallbackBiomeSource;
    private final WorldTopology topology;
    private final SynthTemplates templates;
    private final SyntheticLighting lighting;
    private final PalettedContainerFactory containerFactory;
    private final Logger logger;
    private final int minY;
    private final int worldHeight;
    private final int sectionCount;
    private final int heightBits;
    private final AtomicBoolean circuitTripped = new AtomicBoolean(false);

    CustomBukkitPipeline(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        ChunkGenerator bukkitGen,
        NmsBridge.QuartBiomeLookup fallbackBiomeSource,
        WorldTopology topology,
        SynthTemplates templates,
        SyntheticLighting lighting,
        Logger logger
    ) {
        this.level = level;
        this.encoder = encoder;
        this.bukkitGen = bukkitGen;
        this.worldInfo = level.getWorld();
        this.biomeProvider = level.getWorld().getBiomeProvider();
        this.fallbackBiomeSource = fallbackBiomeSource;
        this.topology = topology;
        this.templates = templates;
        this.lighting = lighting;
        this.containerFactory = level.palettedContainerFactory();
        this.logger = logger;
        this.minY = topology.minY();
        this.worldHeight = topology.worldHeight();
        this.sectionCount = level.getSectionsCount();
        this.heightBits = Mth.ceillog2(worldHeight + 1);
    }

    boolean isTripped() {
        return circuitTripped.get();
    }

    ChunkFrame synthesize(int cx, int cz) {
        if (circuitTripped.get()) return encoder.emptyFrame;
        SynthScratch sc = SynthScratch.POOL.get();
        PalettedContainer<Holder<Biome>> sharedBiomes = resolveBiomes(cx, cz, sc);

        LevelChunkSection[] sections = new LevelChunkSection[sectionCount];
        for (int i = 0; i < sectionCount; i++) {
            sections[i] = new LevelChunkSection(containerFactory.createForBlockStates(), sharedBiomes);
        }
        ProtoChunk proto = new ProtoChunk(
            new ChunkPos(cx, cz), UpgradeData.EMPTY, sections,
            new ProtoChunkTicks<>(), new ProtoChunkTicks<>(), level, containerFactory, null
        );

        try {
            NmsBridge.runCustomBukkitGenerator(level, bukkitGen, proto, cx, cz);
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            if (circuitTripped.compareAndSet(false, true) && logger != null) {
                logger.log(Level.INFO,
                    "Disabling off-screen synthesis for custom generator " + bukkitGen.getClass().getSimpleName()
                        + " in world '" + level.getWorld().getName()
                        + "' after async generation error (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")");
            }
            return encoder.emptyFrame;
        }

        int highestNonAirSec = -1;
        for (int i = sectionCount - 1; i >= 0; i--) {
            LevelChunkSection s = sections[i];
            if (s == null || s.hasOnlyAir()) {
                sections[i] = null;
            } else if (highestNonAirSec < 0) {
                highestNonAirSec = i;
            }
        }
        if (highestNonAirSec < 0) {
            return encoder.emptyFrame;
        }

        int[] surface = sc.surface;
        int minSurfaceY = Integer.MAX_VALUE;
        int maxSurfaceY = Integer.MIN_VALUE;
        for (int col = 0; col < 256; col++) {
            int lx = col & 15;
            int lz = col >> 4;
            int found = minY;
            outer:
            for (int si = highestNonAirSec; si >= 0; si--) {
                LevelChunkSection s = sections[si];
                if (s == null) continue;
                int baseY = minY + (si << 4);
                for (int ly = 15; ly >= 0; ly--) {
                    if (!s.getBlockState(lx, ly, lz).isAir()) {
                        found = baseY + ly + 1;
                        break outer;
                    }
                }
            }
            surface[col] = found;
            if (found < minSurfaceY) minSurfaceY = found;
            if (found > maxSurfaceY) maxSurfaceY = found;
        }

        ChunkFrameEncoder.Snapshot snap = sc.borrowSnapshot(sectionCount);
        System.arraycopy(sections, 0, snap.sections, 0, sectionCount);
        snap.heights.put(Heightmap.Types.WORLD_SURFACE, sc.packHeightmapPooled(surface, minY, worldHeight, heightBits));
        if (topology.hasSky()) {
            lighting.fillSkyLight(snap, surface, minSurfaceY, maxSurfaceY, snap.sections, sc);
        }
        try {
            lighting.fillBlockLight(cx, cz, snap, sc);
        } finally {
            sc.clearNeighbors();
        }
        return encoder.packSynthetic(cx, cz, snap);
    }

    private PalettedContainer<Holder<Biome>> resolveBiomes(int cx, int cz, SynthScratch sc) {
        if (biomeProvider != null) {
            try {
                int bx = cx << 4;
                int bz = cz << 4;
                int sampleY = Math.max(minY, topology.seaLevel());
                Holder<Biome> fallback = topology.fallbackBiome();
                Holder<Biome> first = null;
                boolean uniform = true;
                for (int qz = 0; qz < 4; qz++) {
                    for (int qx = 0; qx < 4; qx++) {
                        Holder<Biome> b = NmsBridge.resolveBukkitBiome(
                            biomeProvider, worldInfo, bx + (qx << 2) + 2, sampleY, bz + (qz << 2) + 2, fallback
                        );
                        sc.biomes4x4[(qz << 2) | qx] = b;
                        if (first == null) first = b;
                        else if (b != first) uniform = false;
                    }
                }
                if (first != null) {
                    return uniform
                        ? templates.singleBiomeContainerFor(first)
                        : templates.buildProjectedBiomeContainer(sc.biomes4x4);
                }
            } catch (Error e) {
                throw e;
            } catch (Throwable ignored) {}
        }
        if (fallbackBiomeSource != null) {
            sc.sampleSurfaceBiomes(fallbackBiomeSource, cx, cz, Math.max(minY, topology.seaLevel()) >> 2, null);
            if (sc.uniqueBiomeCount == 1) return templates.singleBiomeContainerFor(sc.uniqueBiomes[0]);
            if (sc.uniqueBiomeCount > 1) return templates.buildProjectedBiomeContainer(sc.biomes4x4);
        }
        return templates.singleBiomeContainerFor(topology.fallbackBiome());
    }
}
