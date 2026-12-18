package dev.skyhorizons.platform;

import dev.skyhorizons.chunk.FrameCache;
import dev.skyhorizons.chunk.HorizonScheduler;
import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.core.MetricsSnapshot;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.nms.NmsBridge;
import dev.skyhorizons.synth.ChunkSynthesizer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Manages per-world {@link WorldChunkService} lifecycle. */
public final class WorldLifecycle {
    private final Plugin plugin;
    private final Supplier<PluginConfig> configSupplier;
    private final Supplier<FrameCache> cacheSupplier;
    private final HorizonScheduler scheduler;
    private final Executor ioWorkers, encodeWorkers;
    private final Supplier<Executor> synthWorkers;
    private final Semaphore chunkSlots, lightLoads;
    private final LongAdder dedupedInvalidates, synthGenerated;
    private final Consumer<UUID> onWorldClose;
    private final Logger logger;
    private final Map<ServerLevel, WorldChunkService> worlds = new ConcurrentHashMap<>();

    public WorldLifecycle(
        Plugin plugin, Supplier<PluginConfig> configSupplier, Supplier<FrameCache> cacheSupplier,
        HorizonScheduler scheduler, Executor ioWorkers, Executor encodeWorkers, Supplier<Executor> synthWorkers,
        Semaphore chunkSlots, Semaphore lightLoads, LongAdder dedupedInvalidates, LongAdder synthGenerated,
        Consumer<UUID> onWorldClose, Logger logger
    ) {
        this.plugin = plugin;
        this.configSupplier = configSupplier;
        this.cacheSupplier = cacheSupplier;
        this.scheduler = scheduler;
        this.ioWorkers = ioWorkers;
        this.encodeWorkers = encodeWorkers;
        this.synthWorkers = synthWorkers;
        this.chunkSlots = chunkSlots;
        this.lightLoads = lightLoads;
        this.dedupedInvalidates = dedupedInvalidates;
        this.synthGenerated = synthGenerated;
        this.onWorldClose = onWorldClose;
        this.logger = logger;
    }

    public WorldChunkService get(ServerLevel level) { return level == null ? null : worlds.get(level); }
    public WorldChunkService get(World world) { ServerLevel l = NmsBridge.INSTANCE.levelOf(world); return l == null ? null : worlds.get(l); }
    public int count() { return worlds.size(); }
    public Collection<WorldChunkService> activeServices() { return worlds.values(); }

    public boolean isDimensionEnabled(ResourceKey<Level> dimension) {
        if (dimension == null) return false;
        for (ServerLevel level : worlds.keySet()) if (dimension.equals(level.dimension())) return true;
        return false;
    }

    public void open(World world) {
        ServerLevel level = NmsBridge.INSTANCE.levelOf(world);
        if (level == null) return;
        PluginConfig cfg = configSupplier.get();
        String worldName = world.getName();
        if (!cfg.isWorldEnabled(worldName)) return;
        try {
            worlds.computeIfAbsent(level, ignored -> {
                var deps = new WorldChunkService.SharedDeps(
                    plugin, cfg, cacheSupplier.get(), scheduler, ioWorkers, encodeWorkers, synthWorkers,
                    chunkSlots, lightLoads, dedupedInvalidates, synthGenerated, logger);
                WorldChunkService svc = new WorldChunkService(deps, level, worldName, world.getWorldPath());
                if (svc.synthesizerStrategy() != ChunkSynthesizer.Strategy.DISABLED) {
                    logger.info("World '" + world.getName() + "' synthesis strategy: " + svc.synthesizerStrategy());
                }
                return svc;
            });
        } catch (RuntimeException | LinkageError e) {
            logger.log(java.util.logging.Level.WARNING, "Native view only in " + world.getName(), e);
        }
    }

    public void close(World world) {
        if (world == null) return;
        if (onWorldClose != null) onWorldClose.accept(world.getUID());
        ServerLevel level = NmsBridge.INSTANCE.levelOf(world);
        if (level != null) {
            WorldChunkService removed = worlds.remove(level);
            if (removed != null) removed.close();
        }
    }

    public void openAllLoaded() { for (World w : Bukkit.getWorlds()) open(w); }
    public void closeAll() { worlds.values().forEach(WorldChunkService::close); worlds.clear(); }
    public void invalidateAll() { worlds.values().forEach(WorldChunkService::invalidateAll); }

    public MetricsSnapshot.WorldSummary summary() {
        List<String> active = new ArrayList<>(), disabled = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            WorldChunkService svc = get(w);
            if (svc != null) {
                var strat = svc.synthesizerStrategy();
                boolean ax = svc.encoder.hasAntiXray();
                if (strat != ChunkSynthesizer.Strategy.DISABLED || ax) {
                    StringBuilder sb = new StringBuilder(w.getName()).append(" (");
                    if (strat != ChunkSynthesizer.Strategy.DISABLED) {
                        sb.append(strat.name());
                        if (ax) sb.append(", ");
                    }
                    if (ax) sb.append("anti-xray");
                    sb.append(')');
                    active.add(sb.toString());
                } else {
                    active.add(w.getName());
                }
            } else {
                disabled.add(w.getName());
            }
        }
        return new MetricsSnapshot.WorldSummary(active, disabled);
    }
}
