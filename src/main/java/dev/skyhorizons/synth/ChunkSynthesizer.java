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
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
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
        CUSTOM_BUKKIT
    }

    static final int CIRCUIT_BREAKER_THRESHOLD = 3;
    static final int EMPTY_DEMOTE_THRESHOLD = 16;

    private final ServerLevel level;
    private final ChunkFrameEncoder encoder;
    private final Logger logger;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicInteger customEmptyStreak = new AtomicInteger();

    private volatile Strategy strategy;
    private WorldTopology topology;
    private SyntheticLighting lighting;
    private SynthTemplates templates;
    private StructureIndex flatStructures;
    private Noise3DPipeline noise3D;
    private CustomBukkitPipeline customBukkit;

    public ChunkSynthesizer(
        ServerLevel level,
        ChunkFrameEncoder encoder,
        boolean enabled,
        boolean forceVoid,
        boolean structuresEnabled,
        boolean treesEnabled,
        Logger logger
    ) {
        this.level = level;
        this.encoder = encoder;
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
            ChunkBorderIndex borderIndex = new ChunkBorderIndex();

            PalettedContainerFactory containerFactory = level.palettedContainerFactory();
            LevelChunkSection solidStoneSection = new LevelChunkSection(
                new PalettedContainer<>(topology.defaultBlock(), containerFactory.blockStatesStrategy()),
                new PalettedContainer<>(topology.fallbackBiome(), containerFactory.biomeStrategy())
            );
            solidStoneSection.recalcBlockCounts();
            byte[] solidStoneBytes = encoder.preEncodeSection(solidStoneSection);

            this.lighting = new SyntheticLighting(
                level, borderIndex, solidStoneSection,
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
                    topology, templates, lighting, borderIndex,
                    structures,
                    (decorator != null && decorator.isUsable()) ? decorator : null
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
            } else {
                this.strategy = Strategy.VOID;
            }
        } catch (Throwable t) {
            if (t instanceof Error && !(t instanceof LinkageError || t instanceof AssertionError)) throw t;
            this.strategy = Strategy.VOID;
            this.topology = null;
            this.lighting = null;
            this.templates = null;
            this.flatStructures = null;
            this.noise3D = null;
            this.customBukkit = null;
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

    public ChunkFrame synthesize(int cx, int cz) {
        Strategy s = strategy;
        if (s == Strategy.DISABLED || s == Strategy.VOID) return encoder.emptyFrame;
        try {
            ChunkFrame frame = switch (s) {
                case NOISE_3D -> noise3D.synthesize(cx, cz);
                case FLAT -> synthesizeFlat(cx, cz);
                case CUSTOM_BUKKIT -> customBukkit.synthesize(cx, cz);
                default -> encoder.emptyFrame;
            };
            if (consecutiveFailures.get() != 0) consecutiveFailures.lazySet(0);
            if (s == Strategy.CUSTOM_BUKKIT) {
                if (customBukkit.isTripped()) {
                    this.strategy = Strategy.DISABLED;
                    return encoder.emptyFrame;
                }
                int streak = customEmptyStreak.get();
                if (streak >= 0) {
                    if (frame == encoder.emptyFrame) {
                        if (customEmptyStreak.incrementAndGet() >= EMPTY_DEMOTE_THRESHOLD) {
                            demoteToVoid("produced " + EMPTY_DEMOTE_THRESHOLD + " consecutive empty chunks");
                        }
                    } else if (frame != null) {
                        customEmptyStreak.set(-1);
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
}
