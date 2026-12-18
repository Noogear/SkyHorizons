package dev.skyhorizons.platform;

import dev.skyhorizons.chunk.FrameCache;
import dev.skyhorizons.chunk.HorizonScheduler;
import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.core.MetricsSnapshot;
import dev.skyhorizons.core.PluginConfig;
import dev.skyhorizons.core.ScratchPool;
import dev.skyhorizons.core.TokenBucket;
import dev.skyhorizons.farplayer.FarPlayerIndex;
import dev.skyhorizons.farplayer.FarPlayerSession;
import dev.skyhorizons.nms.NmsNbtReader;
import dev.skyhorizons.nms.NmsPlatformInfo;
import dev.skyhorizons.nms.NmsTransport;
import dev.skyhorizons.stream.HorizonStreamer;
import dev.skyhorizons.stream.PacketObserver;
import dev.skyhorizons.stream.PlayerSessionHandler;
import io.netty.channel.Channel;
import io.papermc.paper.connection.PaperCommonConnection;
import io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/** Composition root for SkyHorizons v2. */
public final class SkyHorizonsPlugin extends JavaPlugin {
    private static volatile SkyHorizonsPlugin instance;

    private volatile PluginConfig config;
    private volatile FrameCache cache;
    private volatile TokenBucket globalBucket;
    private volatile ExternalHooks.Bedrock bedrock;
    private volatile boolean stopped;

    private HorizonScheduler scheduler;
    private ExecutorService ioWorkers, encodeWorkers;
    private volatile ExecutorService synthWorkers;
    private int synthWorkerCount;
    private Semaphore chunkSlots, lightLoads;
    private int maxChunkSlots, workerCount;
    private WorldLifecycle worldLifecycle;
    private FarPlayerIndex farPlayers;
    private ExternalHooks.Permissions permissions;

    private final Object lifecycleLock = new Object();
    private final Map<Channel, PlayerSessionHandler> sessions = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicBoolean> permissionDirty = new ConcurrentHashMap<>();
    private final LongAdder realSends = new LongAdder(), airSends = new LongAdder(), directSends = new LongAdder(),
        fallbackSends = new LongAdder(), wireBytes = new LongAdder(), dedupedInvalidates = new LongAdder(),
        suppressedPromotions = new LongAdder(), synthGenerated = new LongAdder();
    private long startNanos;

    // Public API for skyblock plugins / FAWE scripts to force immediate refresh of modified chunks.
    public static void invalidate(World world, int chunkX, int chunkZ) {
        SkyHorizonsPlugin plugin = instance;
        if (plugin == null || plugin.stopped || world == null || plugin.worldLifecycle == null) return;
        WorldChunkService source = plugin.worldLifecycle.get(world);
        if (source != null) source.invalidate(chunkX, chunkZ, true);
    }

    public static void invalidate(World world) {
        SkyHorizonsPlugin plugin = instance;
        if (plugin == null || plugin.stopped || world == null || plugin.worldLifecycle == null) return;
        WorldChunkService source = plugin.worldLifecycle.get(world);
        if (source != null) source.invalidateAll();
    }

    @Override
    public void onEnable() {
        instance = this;
        startNanos = System.nanoTime();
        stopped = false;
        saveDefaultConfig();
        try {
            config = PluginConfig.read(getConfig(), loadStripConfig());
        } catch (IllegalArgumentException e) {
            getLogger().severe("Invalid configuration: " + e.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        bedrock = ExternalHooks.Bedrock.create(config.bedrockSkip(), getLogger());
        cache = new FrameCache(config.maxBytes(), config.ttl());
        globalBucket = TokenBucket.shared(config.effectiveGlobalRate(isRawMode()));

        int configuredWorkers = config.workers();
        workerCount = clampWorkerCount(configuredWorkers);
        if (workerCount < configuredWorkers) {
            getLogger().info("Clamped encoder workers from " + configuredWorkers + " to " + workerCount
                + " (" + Runtime.getRuntime().availableProcessors() + " available processors)");
        }
        maxChunkSlots = 256;
        chunkSlots = new Semaphore(maxChunkSlots);
        lightLoads = new Semaphore(Math.max(4, workerCount * 2));
        ioWorkers = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("SkyHorizons-IO-", 1).factory());
        encodeWorkers = newDaemonPool(workerCount, "SkyHorizons-Encode",
            Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));

        farPlayers = new FarPlayerIndex();
        scheduler = new HorizonScheduler(() -> worldLifecycle == null ? List.of() : worldLifecycle.activeServices(),
            config.deltaIntervalTicks() * 50_000_000L, getLogger());
        worldLifecycle = new WorldLifecycle(this, () -> config, () -> cache, scheduler,
            ioWorkers, encodeWorkers, this::lazySynthWorkers, chunkSlots, lightLoads, dedupedInvalidates, synthGenerated,
            farPlayers::clearWorld, getLogger());
        worldLifecycle.openAllLoaded();

        permissions = Bukkit.getPluginManager().isPluginEnabled("LuckPerms")
            ? ExternalHooks.Permissions.hook(this, this::markPermissionDirty, this::markAllPermissionsDirty, getLogger())
            : ExternalHooks.Permissions.polling();
        Bukkit.getPluginManager().registerEvents(new PlatformListeners(this), this);
        AdminCommands.register(this);

        logProxyCompressionStatus();

        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().run(this, task -> onPlayerJoin(player), null);
        }
    }

    @Override
    public void onDisable() {
        synchronized (lifecycleLock) {
            stopped = true;
            instance = null;
            if (permissions != null) permissions.close();
            permissionDirty.clear();
            sessions.forEach((ch, h) -> { if (ch.isActive()) ch.eventLoop().execute(h::detach); });
            sessions.clear();
            if (worldLifecycle != null) worldLifecycle.closeAll();
            if (farPlayers != null) farPlayers.clear();
            if (scheduler != null) scheduler.close();
            shutdownPool(ioWorkers);
            shutdownPool(encodeWorkers);
            shutdownSynthPool();
            ScratchPool.closeAll();
            NmsNbtReader.clearCaches();
        }
    }

    public WorldLifecycle worlds() { return worldLifecycle; }

    public void onPlayerConfigure(PlayerConnectionInitialConfigureEvent event) {
        if (stopped) return;
        var connection = event.getConnection();
        UUID id = connection.getProfile().getId();
        if ((id != null && bedrock.isBedrock(id)) || !(connection instanceof PaperCommonConnection<?> paper)) return;
        try {
            Channel ch = NmsTransport.channel(paper);
            if (!NmsPlatformInfo.isFakeChannel(ch)) {
                ch.eventLoop().execute(() -> attachChannel(ch));
            }
        } catch (ReflectiveOperationException | LinkageError e) {
            getLogger().warning("Attaching after login: " + e);
        }
    }

    private void attachChannel(Channel channel) {
        if (stopped || NmsPlatformInfo.isFakeChannel(channel)
            || channel.pipeline().get(PlayerSessionHandler.NAME) != null
            || channel.pipeline().get("packet_handler") == null) return;
        sessions.computeIfAbsent(channel, ch -> {
            var streamerDeps = new HorizonStreamer.SharedDeps(() -> config, globalBucket, isRawMode(),
                directSends, fallbackSends, realSends, airSends, wireBytes);
            var sessionDeps = new PlayerSessionHandler.SessionDeps(streamerDeps, () -> config, () -> stopped,
                worldLifecycle::get, worldLifecycle::isDimensionEnabled, suppressedPromotions, getLogger());
            var handler = new PlayerSessionHandler(sessionDeps, new FarPlayerSession(farPlayers, () -> config.farPlayers()));
            ch.pipeline().addBefore("packet_handler", PlayerSessionHandler.NAME, handler);
            ch.closeFuture().addListener(f -> sessions.remove(ch, handler));
            return handler;
        });
    }

    public void onPlayerJoin(Player player) { syncPlayerSession(player, true); }
    public void onPlayerChangedWorld(Player player) { syncPlayerSession(player, false); }

    private void syncPlayerSession(Player player, boolean initialJoin) {
        if (stopped) return;
        Channel ch = NmsPlatformInfo.channelOf(player);
        if (NmsPlatformInfo.isFakeChannel(ch)) return;
        UUID uuid = player.getUniqueId();
        if (bedrock.isBedrock(uuid)) {
            permissionDirty.remove(uuid);
            ch.eventLoop().execute(() -> {
                PlayerSessionHandler removed = sessions.remove(ch);
                if (removed != null) removed.detach();
            });
            return;
        }
        ServerPlayer handle = NmsPlatformInfo.handleOf(player);
        if (handle == null) return;
        ServerLevel level = handle.level();
        WorldChunkService source = worldLifecycle.get(level);
        int dist = permittedDistance(player), vanilla = Math.max(2, NmsPlatformInfo.sendViewDistance(handle));
        double px = handle.getX(), py = handle.getY(), pz = handle.getZ();
        if (source != null && source.farPlayersEnabled) farPlayers.update(handle);
        else farPlayers.remove(uuid);

        if (!initialJoin) {
            ch.eventLoop().execute(() -> {
                attachChannel(ch);
                PlayerSessionHandler h = sessions.get(ch);
                if (h != null && !h.isRemoved()) h.updateSessionWorld(level, source, px, py, pz, dist, vanilla);
            });
            return;
        }

        var dirtyFlag = new AtomicBoolean(false);
        permissionDirty.put(uuid, dirtyFlag);
        ch.closeFuture().addListener(f -> permissionDirty.remove(uuid, dirtyFlag));

        ch.eventLoop().execute(() -> {
            attachChannel(ch);
            PlayerSessionHandler h = sessions.get(ch);
            if (h != null && !h.isRemoved()) {
                h.joined();
                h.bindSession(uuid, handle.getId(), level, source, px, py, pz, dist, vanilla);
            }
        });

        // Adaptive Folia-safe per-player regional sampler: 5-tick fast path when far-players enabled, 20-tick otherwise.
        final int periodTicks = config.farPlayers().enabled() ? FarPlayerSession.TIER1_TICKS : 20;
        final int permModulo = Math.max(1, 250 / periodTicks);
        player.getScheduler().runAtFixedRate(this, new Consumer<ScheduledTask>() {
            int permTicks = Math.floorMod(uuid.hashCode(), permModulo);
            int slowTicks = 0;
            int lastDistance = dist;
            int lastVanilla = vanilla;
            PlayerSessionHandler cachedHandler;

            @Override
            public void accept(ScheduledTask task) {
                if (stopped || !ch.isActive()) {
                    permissionDirty.remove(uuid, dirtyFlag);
                    farPlayers.remove(uuid);
                    task.cancel();
                    return;
                }
                var fp = config.farPlayers();
                if (fp.enabled()) {
                    WorldChunkService svc = worldLifecycle.get(handle.level());
                    if (svc == null || !svc.farPlayersEnabled) {
                        farPlayers.remove(uuid);
                    } else if (sessions.size() > 1) {
                        boolean sampleSlow = false;
                        if (slowTicks <= 0) {
                            sampleSlow = true;
                            slowTicks = fp.slowSampleTicks();
                        }
                        slowTicks -= periodTicks;
                        farPlayers.update(handle, sampleSlow);
                    }
                }
                if ((dirtyFlag.get() && dirtyFlag.getAndSet(false))
                    || (!(permissions != null && permissions.eventDriven) && ++permTicks % permModulo == 0)) {
                    int nextDist = permittedDistance(player);
                    int nextVanilla = Math.max(2, NmsPlatformInfo.sendViewDistance(handle));
                    if (nextDist != lastDistance || nextVanilla != lastVanilla) {
                        lastDistance = nextDist;
                        lastVanilla = nextVanilla;
                        var handler = cachedHandler;
                        if (handler == null || handler.isRemoved()) handler = cachedHandler = sessions.get(ch);
                        if (handler != null) handler.updateSessionPermission(nextDist, nextVanilla);
                    }
                }
            }
        }, () -> {
            permissionDirty.remove(uuid, dirtyFlag);
            farPlayers.remove(uuid);
        }, periodTicks, periodTicks);
    }

    public void onPlayerQuit(Player player) {
        permissionDirty.remove(player.getUniqueId());
        farPlayers.remove(player.getUniqueId());
    }

    private void runOnSession(Player player, Consumer<PlayerSessionHandler> action) {
        runOnSession(NmsPlatformInfo.channelOf(player), action);
    }

    private void runOnSession(Channel ch, Consumer<PlayerSessionHandler> action) {
        if (ch != null && ch.isActive()) {
            ch.eventLoop().execute(() -> {
                PlayerSessionHandler h = sessions.get(ch);
                if (h != null && !h.isRemoved()) action.accept(h);
            });
        }
    }

    public void setFarPlayerHidden(Player viewer, UUID target, boolean hidden) {
        runOnSession(viewer, h -> h.setFarPlayerHidden(target, hidden));
    }

    public void onCrossWorldTeleport(Player player) {
        runOnSession(player, PlayerSessionHandler::teleport);
    }

    public synchronized void onLuckPermsStateChanged(boolean enabled) {
        if (stopped) return;
        if (permissions != null) permissions.close();
        permissions = enabled
            ? ExternalHooks.Permissions.hook(this, this::markPermissionDirty, this::markAllPermissionsDirty, getLogger())
            : ExternalHooks.Permissions.polling();
        markAllPermissionsDirty();
    }

    public boolean hasActiveSession(Player player) {
        Channel ch = NmsPlatformInfo.channelOf(player);
        return ch != null && sessions.containsKey(ch);
    }

    public String diagnoseNoSession(Player player) {
        if (bedrock != null && bedrock.isBedrock(player.getUniqueId())) return "Bedrock player skipped";
        Channel ch = NmsPlatformInfo.channelOf(player);
        if (NmsPlatformInfo.isFakeChannel(ch)) return "fake/embedded channel skipped";
        if (worldLifecycle != null && worldLifecycle.get(player.getWorld()) == null) return "world disabled";
        return "not attached";
    }

    private void markPermissionDirty(UUID uuid) {
        var flag = permissionDirty.get(uuid);
        if (flag != null) flag.set(true);
    }

    private void markAllPermissionsDirty() {
        for (var flag : permissionDirty.values()) flag.set(true);
    }

    private int permittedDistance(Player player) {
        int result = 0;
        for (var grant : player.getEffectivePermissions()) {
            if (grant.getValue()) result = Math.max(result, PluginConfig.distanceFor(grant.getPermission()));
        }
        return result == 0 ? config.distance() : result;
    }

    public boolean isRawMode() { return NmsPlatformInfo.compressionThreshold() < 0; }

    public String transportMode() {
        String base = isRawMode() ? "raw" : "compressed", proxy = NmsPlatformInfo.proxyLabel();
        return proxy.isEmpty() ? base : base + "/" + proxy;
    }

    private void logProxyCompressionStatus() {
        int threshold = NmsPlatformInfo.compressionThreshold();
        if (NmsPlatformInfo.isVelocityProxy()) {
            if (threshold < 0) getLogger().info("Velocity proxy detected (network-compression-threshold=-1); raw direct path enabled.");
            else getLogger().warning("Velocity proxy detected with backend compression enabled (threshold=" + threshold + ").");
        } else if (NmsPlatformInfo.isBungeeProxy() && threshold < 0) {
            getLogger().info("BungeeCord proxy detected (network-compression-threshold=-1); raw direct path enabled.");
        }
    }

    private FileConfiguration loadStripConfig() {
        File file = new File(getDataFolder(), "strip.yml");
        if (!file.exists()) saveResource("strip.yml", false);
        return YamlConfiguration.loadConfiguration(file);
    }

    public void reloadFromCommand(CommandSender sender) {
        synchronized (lifecycleLock) {
            if (stopped) return;
            reloadConfig();
            PluginConfig next;
            try { next = PluginConfig.read(getConfig(), loadStripConfig()); }
            catch (IllegalArgumentException e) { sender.sendMessage("Reload failed: " + e.getMessage()); return; }
            boolean resetSynthPool = !next.terrainSynthesis().enabled()
                || (synthWorkers != null && synthWorkerCount != clampWorkerCount(next.terrainSynthesis().workers()));
            // Close existing world services before replacing cache so in-flight jobs cannot pollute the new FrameCache.
            worldLifecycle.closeAll();
            if (resetSynthPool) shutdownSynthPool();
            config = next;
            bedrock = ExternalHooks.Bedrock.create(next.bedrockSkip(), getLogger());
            cache = new FrameCache(next.maxBytes(), next.ttl());
            worldLifecycle.openAllLoaded();
            scheduler.setDeltaIntervalNs(next.deltaIntervalTicks() * 50_000_000L);
            if (!next.farPlayers().enabled()) {
                farPlayers.clear();
            } else if (!next.farPlayers().disabledWorlds().isEmpty()) {
                for (World world : Bukkit.getWorlds()) {
                    if (!next.farPlayers().isEnabledIn(world.getName())) {
                        farPlayers.clearWorld(world.getUID());
                    }
                }
            }
            boolean raw = isRawMode();
            globalBucket.updateRate(next.effectiveGlobalRate(raw));
            long playerRate = next.effectivePlayerRate(raw);
            sessions.forEach((ch, h) -> ch.eventLoop().execute(() -> { h.updateRate(playerRate); h.resetObserver(); h.teleport(); }));
            markAllPermissionsDirty();
            sender.sendMessage("SkyHorizons reloaded (distance=" + next.distance() + ", worlds=" + worldLifecycle.count() + ").");
        }
    }

    public void refreshFromCommand(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            worldLifecycle.invalidateAll();
            sessions.forEach((ch, h) -> ch.eventLoop().execute(h::teleport));
            sender.sendMessage("Refreshed all worlds.");
            return;
        }
        WorldChunkService svc = worldLifecycle.get(player.getWorld());
        if (svc != null) svc.invalidateAll();
        runOnSession(player, PlayerSessionHandler::teleport);
        sender.sendMessage("Refreshed your horizon view.");
    }

    public MetricsSnapshot.GlobalSnapshot globalSnapshot() {
        PluginConfig cfg = config;
        FrameCache fc = cache;
        var ws = worldLifecycle.summary();
        int totalQueued = 0, congested = 0, totalReplicas = 0;
        for (PlayerSessionHandler h : sessions.values()) {
            totalQueued += h.statQueue();
            if (h.isCongested()) congested++;
            PacketObserver obs = h.observer();
            if (obs != null) totalReplicas += obs.activeCount();
        }
        boolean raw = isRawMode();
        return new MetricsSnapshot.GlobalSnapshot(
            Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - startNanos)),
            transportMode(), cfg.distance(), cfg.effectivePlayerRate(raw), cfg.effectiveGlobalRate(raw),
            cfg.real(), cfg.air(), cfg.liveCaptures(), workerCount, maxChunkSlots - chunkSlots.availablePermits(), maxChunkSlots,
            fc.usedBytes(), fc.limitBytes(), fc.size(), fc.hits(), fc.misses(),
            realSends.sum(), airSends.sum(), directSends.sum(), fallbackSends.sum(), wireBytes.sum(),
            dedupedInvalidates.sum(), suppressedPromotions.sum(), synthGenerated.sum(),
            sessions.size(), Bukkit.getOnlinePlayers().size(), totalQueued, congested,
            cfg.bedrockSkip(), cfg.farPlayers().enabled(), farPlayers.size(), totalReplicas,
            permissions != null && permissions.eventDriven, cfg.strip().logic(), cfg.strip().far(),
            cfg.deltaIntervalTicks(), cfg.deltaMaxBlocks(), ws.active(), ws.disabled());
    }

    public MetricsSnapshot.PlayerSnapshot playerSnapshot(Player player) {
        Channel ch = NmsPlatformInfo.channelOf(player);
        PlayerSessionHandler h = ch == null ? null : sessions.get(ch);
        return h == null ? null : h.snapshot(player.getName());
    }

    public List<MetricsSnapshot.PlayerSnapshot> playerSnapshots() {
        List<MetricsSnapshot.PlayerSnapshot> list = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            var snap = playerSnapshot(p);
            if (snap != null) list.add(snap);
        }
        return list;
    }

    private Executor lazySynthWorkers() {
        ExecutorService current = synthWorkers;
        if (current != null || stopped) return current;
        synchronized (this) {
            if (synthWorkers == null && !stopped && config != null && config.terrainSynthesis().enabled()) {
                int count = clampWorkerCount(config.terrainSynthesis().workers());
                synthWorkerCount = count;
                synthWorkers = newDaemonPool(count, "SkyHorizons-Synth", Thread.MIN_PRIORITY);
            }
            return synthWorkers;
        }
    }

    private synchronized void shutdownSynthPool() {
        ExecutorService old = synthWorkers;
        synthWorkers = null;
        synthWorkerCount = 0;
        shutdownPool(old);
    }

    private static int clampWorkerCount(int configured) {
        return Math.min(configured, Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
    }

    private static ExecutorService newDaemonPool(int size, String prefix, int priority) {
        return Executors.newFixedThreadPool(size,
            Thread.ofPlatform().daemon().name(prefix + "-", 1).priority(priority).factory());
    }

    private static void shutdownPool(ExecutorService pool) {
        if (pool == null) return;
        pool.shutdownNow();
        try { pool.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
