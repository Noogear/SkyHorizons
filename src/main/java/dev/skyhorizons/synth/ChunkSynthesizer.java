package dev.skyhorizons.synth;

import dev.skyhorizons.codec.ChunkFrame;
import dev.skyhorizons.codec.ChunkFrameEncoder;
import dev.skyhorizons.nms.NmsBridge;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Slim public facade, adaptive strategy router, sync template fast-path,
 * and fault-isolation guard for off-engine synthetic horizon chunks.
 */
public final class ChunkSynthesizer {
    public enum Strategy {
        DISABLED,
        VOID,
        NOISE_3D,
        FLAT,
        CUSTOM_BUKKIT,
        COLUMN_25D
    }

    /** Multi-scale prime-offset probes avoiding origin spawn islands, 512/1000 grids, and End void rings. */
    static final int[][] VOID_PROBE_COORDS = {
        {211, 317},
        {-419, 613},
        {1217, -823},
        {-1601, -1307}
    };
    static final int CIRCUIT_BREAKER_THRESHOLD = 3;
    static final int EMPTY_DEMOTE_THRESHOLD = 16;

    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final Logger logger;
    private final LongConsumer onUndergroundUpgrade;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicInteger col25dEmptyStreak = new AtomicInteger();

    private volatile Strategy strategy;
    private WorldTopology topology;
    private UndergroundWavefront wavefront;
    private SyntheticLighting lighting;
    private SynthTemplates templates;
    private StructureIndex flatStructures;
    private Noise3DPipeline noise3D;
    private CustomBukkitPipeline customBukkit;
    private Column25DPipeline column25D;

    public ChunkSynthesizer(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        boolean enabled,
        boolean forceVoid,
        boolean structuresEnabled,
        boolean treesEnabled,
        LongConsumer onUndergroundUpgrade,
        Logger logger
    ) {
        this.level = level;
        this.encoder = encoder;
        this.onUndergroundUpgrade = onUndergroundUpgrade;
        this.logger = logger;

        if (!enabled) {
            this.strategy = Strategy.DISABLED;
            return;
        }
        if (forceVoid) {
            this.strategy = Strategy.VOID;
            return;
        }

        try {
            var chunkSource = level.getChunkSource();
            ChunkGenerator rawGenerator = chunkSource.getGenerator();
            boolean isCustomBukkit = NmsBridge.isCustomTerrainGenerator(level, rawGenerator);
            ChunkGenerator unwrapped = isCustomBukkit
                ? rawGenerator
                : NmsBridge.unwrapGenerator(rawGenerator);
            RandomState rs = chunkSource.randomState();
            this.topology = WorldTopology.introspect(level, unwrapped);
            this.wavefront = new UndergroundWavefront();
            ChunkBorderIndex borderIndex = new ChunkBorderIndex();

            PalettedContainerFactory containerFactory = level.palettedContainerFactory();
            LevelChunkSection solidStoneSection = new LevelChunkSection(
                new PalettedContainer<>(topology.defaultBlock(), containerFactory.blockStatesStrategy()),
                new PalettedContainer<>(topology.fallbackBiome(), containerFactory.biomeStrategy())
            );
            solidStoneSection.recalcBlockCounts();
            byte[] solidStoneBytes = encoder.preEncodeSection(solidStoneSection);

            this.lighting = new SyntheticLighting(
                level, topology, borderIndex, solidStoneSection,
                topology.minY(), level.getMinSectionY(), level.getSectionsCount()
            );
            this.templates = new SynthTemplates(level, encoder, topology, solidStoneSection, solidStoneBytes);

            Climate.Sampler climateSampler = NmsBridge.INSTANCE.resolveSampler(rs);
            NmsBridge.QuartBiomeLookup noiseBiomeSource = NmsBridge.INSTANCE.resolveNoiseBiomeSource(
                unwrapped.getBiomeSource(), rs, climateSampler
            );
            Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);

            if (isCustomBukkit) {
                this.customBukkit = new CustomBukkitPipeline(
                    level, encoder, level.getWorld().getGenerator(),
                    noiseBiomeSource, topology, templates, lighting, logger
                );
                this.strategy = Strategy.CUSTOM_BUKKIT;
            } else if (unwrapped instanceof NoiseBasedChunkGenerator nbcg) {
                StructureIndex structures = tryCreateStructureIndex(structuresEnabled, unwrapped, rs, climateSampler);
                MacroFeatureDecorator decorator = treesEnabled
                    ? new MacroFeatureDecorator(level, unwrapped)
                    : null;
                this.noise3D = new Noise3DPipeline(
                    level, encoder, nbcg, rs, biomeRegistry, noiseBiomeSource,
                    topology, templates, lighting, borderIndex, wavefront,
                    structures,
                    (decorator != null && decorator.isUsable()) ? decorator : null,
                    onUndergroundUpgrade
                );
                this.strategy = Strategy.NOISE_3D;
            } else if (unwrapped instanceof FlatLevelSource flat) {
                List<BlockState> layers = flat.settings().getLayers();
                int topNonAir = -1;
                for (int i = Math.min(layers.size(), level.getHeight()) - 1; i >= 0; i--) {
                    BlockState s = layers.get(i);
                    if (s != null && !s.isAir()) {
                        topNonAir = i;
                        break;
                    }
                }
                if (topNonAir < 0) {
                    this.strategy = Strategy.VOID;
                } else {
                    templates.bakeFlatTemplate(flat, layers, topNonAir, lighting);
                    this.flatStructures = tryCreateStructureIndex(structuresEnabled, unwrapped, rs, climateSampler);
                    this.strategy = Strategy.FLAT;
                }
            } else if (looksLikeVoidGenerator(unwrapped, rs, topology.minY())) {
                this.strategy = Strategy.VOID;
            } else {
                StructureIndex structures = tryCreateStructureIndex(structuresEnabled, unwrapped, rs, climateSampler);
                this.column25D = new Column25DPipeline(
                    level, encoder, unwrapped, rs, noiseBiomeSource, topology, templates, lighting, structures
                );
                this.strategy = Strategy.COLUMN_25D;
            }
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            this.strategy = Strategy.VOID;
            this.topology = null;
            this.wavefront = null;
            this.lighting = null;
            this.templates = null;
            this.flatStructures = null;
            this.noise3D = null;
            this.customBukkit = null;
            this.column25D = null;
            if (logger != null) {
                logger.log(Level.WARNING, "Disabling terrain synthesis for world '" + level.getWorld().getName()
                    + "' after initialization error (disk horizon remains active)", t);
            }
        }
    }

    private StructureIndex tryCreateStructureIndex(
        boolean structuresEnabled, ChunkGenerator unwrapped, RandomState rs, Climate.Sampler climateSampler
    ) {
        if (!structuresEnabled) return null;
        try {
            StructureIndex idx = new StructureIndex(level, unwrapped, rs, climateSampler, topology.hasCeiling());
            return idx.isUsable() ? idx : null;
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            return null;
        }
    }

    public Strategy strategy() {
        return strategy;
    }

    public boolean isActive() {
        Strategy s = strategy;
        return s != Strategy.DISABLED && s != Strategy.VOID;
    }

    /**
     * Non-blocking ~50 ns synchronous fast path for {@code DISABLED}, {@code VOID}, and structure-free {@code FLAT} chunks.
     * Returns {@code null} when asynchronous synthesis on {@code synthWorkers} is required.
     */
    public ChunkFrame trySynthesizeFast(int cx, int cz) {
        Strategy s = strategy;
        if (s == Strategy.DISABLED || s == Strategy.VOID) return encoder.emptyFrame;
        if (s == Strategy.FLAT && (flatStructures == null || flatStructures.isCachedEmpty(cx, cz))) {
            return templates.flatFrame();
        }
        return null;
    }

    public CompletableFuture<ChunkFrame> trySynthesizeFastFuture(
        int cx, int cz, CompletableFuture<ChunkFrame> airFuture
    ) {
        Strategy s = strategy;
        if (s == Strategy.DISABLED || s == Strategy.VOID) return airFuture;
        if (s == Strategy.FLAT && (flatStructures == null || flatStructures.isCachedEmpty(cx, cz))) {
            return templates.flatFrameFuture();
        }
        return null;
    }

    public void synthesizeTo(int cx, int cz, Executor encodeWorkers, CompletableFuture<ChunkFrame> future) {
        Strategy s = strategy;
        if (s == Strategy.DISABLED || s == Strategy.VOID) {
            future.complete(encoder.emptyFrame);
            return;
        }
        if (s == Strategy.NOISE_3D) {
            try {
                noise3D.synthesizeTo(cx, cz, encodeWorkers, future);
                if (consecutiveFailures.get() != 0) consecutiveFailures.lazySet(0);
            } catch (Throwable t) {
                if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
                int fails = consecutiveFailures.incrementAndGet();
                if (fails == 1 && logger != null) {
                    logger.log(Level.WARNING, "Terrain synthesis error for world '" + level.getWorld().getName()
                        + "' at (" + cx + "," + cz + ")", t);
                }
                if (fails >= CIRCUIT_BREAKER_THRESHOLD) {
                    demoteToVoid("failed " + CIRCUIT_BREAKER_THRESHOLD + " consecutive times ("
                        + t.getClass().getSimpleName() + ": " + t.getMessage() + ")", t);
                }
                future.complete(encoder.emptyFrame);
            }
            return;
        }
        future.complete(synthesize(cx, cz));
    }

    public ChunkFrame synthesize(int cx, int cz) {
        Strategy s = strategy;
        if (s == Strategy.DISABLED || s == Strategy.VOID) return encoder.emptyFrame;
        try {
            ChunkFrame frame = switch (s) {
                case NOISE_3D -> noise3D.synthesize(cx, cz);
                case FLAT -> synthesizeFlat(cx, cz);
                case CUSTOM_BUKKIT -> customBukkit.synthesize(cx, cz);
                case COLUMN_25D -> column25D.synthesize(cx, cz);
                default -> encoder.emptyFrame;
            };
            if (consecutiveFailures.get() != 0) consecutiveFailures.lazySet(0);
            if (s == Strategy.CUSTOM_BUKKIT && customBukkit.isTripped()) {
                this.strategy = Strategy.DISABLED;
                return encoder.emptyFrame;
            }
            if (s == Strategy.COLUMN_25D || s == Strategy.CUSTOM_BUKKIT) {
                int streak = col25dEmptyStreak.get();
                if (streak >= 0) {
                    if (frame == encoder.emptyFrame) {
                        if (col25dEmptyStreak.incrementAndGet() >= EMPTY_DEMOTE_THRESHOLD) {
                            demoteToVoid("produced " + EMPTY_DEMOTE_THRESHOLD + " consecutive empty chunks");
                        }
                    } else if (frame != null) {
                        col25dEmptyStreak.set(-1);
                    }
                }
            }
            return frame;
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            int fails = consecutiveFailures.incrementAndGet();
            if (fails == 1 && logger != null) {
                logger.log(Level.WARNING, "Terrain synthesis error for world '" + level.getWorld().getName()
                    + "' at (" + cx + "," + cz + ")", t);
            }
            if (fails >= CIRCUIT_BREAKER_THRESHOLD) {
                demoteToVoid("failed " + CIRCUIT_BREAKER_THRESHOLD + " consecutive times ("
                    + t.getClass().getSimpleName() + ": " + t.getMessage() + ")", t);
            }
            return encoder.emptyFrame;
        }
    }

    private ChunkFrame synthesizeFlat(int cx, int cz) {
        StructureIndex si = flatStructures;
        if (si != null) {
            List<StructureStart> starts = si.queryAffecting(cx, cz);
            if (!starts.isEmpty()) {
                return templates.synthesizeFlatWithStructures(cx, cz, starts, si, lighting);
            }
        }
        return templates.flatFrame();
    }

    public void scanUndergroundAroundPlayer(int bx, int by, int bz, int vanillaRadius, int horizonRadius) {
        if (wavefront == null || !isActive()) return;
        wavefront.scanAroundPlayer(
            level, topology.supportsUndergroundHints(), bx, by, bz, vanillaRadius, horizonRadius, onUndergroundUpgrade
        );
    }

    private synchronized void demoteToVoid(String reason) {
        demoteToVoid(reason, null);
    }

    private synchronized void demoteToVoid(String reason, Throwable cause) {
        if (strategy == Strategy.VOID || strategy == Strategy.DISABLED) return;
        strategy = Strategy.VOID;
        if (logger != null) {
            String msg = "Demoting terrain synthesis for world '" + level.getWorld().getName()
                + "' to VOID: " + reason;
            if (cause != null) {
                logger.log(Level.WARNING, msg, cause);
            } else {
                logger.warning(msg);
            }
        }
    }

    private boolean looksLikeVoidGenerator(ChunkGenerator gen, RandomState rs, int minY) {
        try {
            for (int[] probe : VOID_PROBE_COORDS) {
                if (gen.getBaseHeight(probe[0], probe[1], Heightmap.Types.WORLD_SURFACE_WG, level, rs) > minY) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException | LinkageError ignored) {
            return true;
        }
    }
}
