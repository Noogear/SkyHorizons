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
import dev.skyhorizons.nms.NmsPlatformInfo;
import dev.skyhorizons.stream.HorizonStreamer;
import dev.skyhorizons.stream.PacketObserver;
import dev.skyhorizons.stream.PlayerSessionHandler;
import io.netty.channel.Channel;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import net.kyori.adventure.key.Key;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Composition root for SkyHorizons v2. */
public final class SkyHorizonsPlugin extends JavaPlugin {
    private static final Key CHANNEL_KEY = Key.key("skyhorizons", "stream");

    private volatile PluginConfig config;
    private volatile FrameCache cache;
    private volatile TokenBucket globalBucket;
    private volatile ExternalHooks.Bedrock bedrock;
    private volatile boolean stopped;

    private HorizonScheduler scheduler;
    private ExecutorService ioWorkers, encodeWorkers;
    private volatile ExecutorService synthWorkers;
    private int synthWorkerCount;
    private ScheduledExecutorService auxScheduler;
    private ScheduledFuture<?> permissionTask;
    private Semaphore chunkSlots, lightLoads;
    private int maxChunkSlots, workerCount;
    private WorldLifecycle worldLifecycle;
    private FarPlayerIndex farPlayers;
    private ExternalHooks.Permissions permissions;

    private final Map<Channel, PlayerSessionHandler> sessions = new ConcurrentHashMap<>();
    private final Set<UUID> dirtyPermissions = ConcurrentHashMap.newKeySet();
    private final LongAdder realSends = new LongAdder(), airSends = new LongAdder(), directSends = new LongAdder(),
        fallbackSends = new LongAdder(), wireBytes = new LongAdder(), dedupedInvalidates = new LongAdder(),
        suppressedPromotions = new LongAdder(), synthGenerated = new LongAdder();
    private long startNanos;

    @Override
    public void onEnable() {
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

        workerCount = config.workers();
        maxChunkSlots = Math.max(16, workerCount * 16);
        chunkSlots = new Semaphore(maxChunkSlots);
        lightLoads = new Semaphore(Math.max(4, workerCount * 2));
        ioWorkers = newDaemonPool(Math.max(2, Math.min(4, workerCount)), "SkyHorizons-IO");
        encodeWorkers = newDaemonPool(workerCount, "SkyHorizons-Encode");
        auxScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "SkyHorizons-Aux");
            t.setDaemon(true);
            return t;
        });

        farPlayers = new FarPlayerIndex();
        scheduler = new HorizonScheduler(() -> worldLifecycle == null ? List.of() : worldLifecycle.activeServices(),
            config.deltaIntervalTicks() * 50_000_000L, getLogger());
        worldLifecycle = new WorldLifecycle(this, () -> config, () -> cache, scheduler,
            ioWorkers, encodeWorkers, this::lazySynthWorkers, chunkSlots, lightLoads, dedupedInvalidates, synthGenerated, getLogger());
        worldLifecycle.openAllLoaded();

        permissions = ExternalHooks.Permissions.hook(dirtyPermissions::add, this::markAllPermissionsDirty, getLogger());
        ChannelInitializeListenerHolder.addListener(CHANNEL_KEY, this::attachChannel);
        Bukkit.getPluginManager().registerEvents(new PlatformListeners(this), this);
        AdminCommands.register(this);

        schedulePermissionRefresh();
        logProxyCompressionStatus();

        for (Player player : Bukkit.getOnlinePlayers()) {
            Channel ch = NmsPlatformInfo.channelOf(player);
            if (ch != null && ch.isActive()) {
                attachChannel(ch);
                onPlayerJoin(player);
            }
        }
    }

    @Override
    public void onDisable() {
        stopped = true;
        ChannelInitializeListenerHolder.removeListener(CHANNEL_KEY);
        if (permissionTask != null) permissionTask.cancel(false);
        if (permissions != null) permissions.close();
        sessions.forEach((ch, h) -> { if (ch.isActive()) ch.eventLoop().execute(h::detach); });
        sessions.clear();
        if (worldLifecycle != null) worldLifecycle.closeAll();
        if (farPlayers != null) farPlayers.clear();
        if (scheduler != null) scheduler.close();
        shutdownPool(ioWorkers);
        shutdownPool(encodeWorkers);
        shutdownSynthPool();
        shutdownPool(auxScheduler);
        ScratchPool.closeAll();
    }

    public WorldLifecycle worlds() { return worldLifecycle; }

    private void attachChannel(Channel channel) {
        if (stopped || channel == null || !channel.isActive()) return;
        sessions.computeIfAbsent(channel, ch -> {
            var streamerDeps = new HorizonStreamer.SharedDeps(() -> config, globalBucket, isRawMode(),
                directSends, fallbackSends, realSends, airSends, wireBytes);
            var sessionDeps = new PlayerSessionHandler.SessionDeps(streamerDeps, () -> config, () -> stopped,
                worldLifecycle::get, worldLifecycle::isDimensionEnabled, suppressedPromotions, getLogger());
            var handler = new PlayerSessionHandler(sessionDeps, new FarPlayerSession(farPlayers, () -> config.farPlayers()));
            if (ch.pipeline().get(PlayerSessionHandler.NAME) == null) {
                if (ch.pipeline().get("packet_handler") != null) ch.pipeline().addBefore("packet_handler", PlayerSessionHandler.NAME, handler);
                else ch.pipeline().addLast(PlayerSessionHandler.NAME, handler);
            }
            ch.closeFuture().addListener(f -> sessions.remove(ch, handler));
            return handler;
        });
    }

    public void onPlayerJoin(Player player) { syncPlayerSession(player, true); }
    public void onPlayerChangedWorld(Player player) { syncPlayerSession(player, false); }

    private void syncPlayerSession(Player player, boolean initialJoin) {
        if (stopped) return;
        Channel ch = NmsPlatformInfo.channelOf(player);
        if (ch == null || !ch.isActive()) return;
        if (initialJoin && bedrock.isBedrock(player.getUniqueId())) {
            PlayerSessionHandler removed = sessions.remove(ch);
            if (removed != null) ch.eventLoop().execute(removed::detach);
            return;
        }
        ServerPlayer handle = ((CraftPlayer) player).getHandle();
        ServerLevel level = handle.level();
        WorldChunkService source = worldLifecycle.get(level);
        int dist = permittedDistance(player), vanilla = Math.max(2, NmsPlatformInfo.sendViewDistance(handle));
        double px = handle.getX(), py = handle.getY(), pz = handle.getZ();
        if (config.farPlayers().isEnabledIn(player.getWorld().getName())) farPlayers.update(handle);
        else farPlayers.remove(handle.getUUID());
        ch.eventLoop().execute(() -> {
            PlayerSessionHandler h = sessions.get(ch);
            if (h == null || h.isRemoved()) return;
            if (initialJoin) {
                h.joined();
                h.bindSession(handle.getUUID(), handle.getId(), level, source, px, py, pz, dist, vanilla);
            } else {
                h.updateSessionWorld(level, source, px, py, pz, dist, vanilla);
            }
        });
    }

    public void onPlayerQuit(Player player) {
        dirtyPermissions.remove(player.getUniqueId());
        farPlayers.remove(player.getUniqueId());
        Channel ch = NmsPlatformInfo.channelOf(player);
        if (ch != null) sessions.remove(ch);
    }

    private void markAllPermissionsDirty() {
        for (Player p : Bukkit.getOnlinePlayers()) dirtyPermissions.add(p.getUniqueId());
    }

    private void schedulePermissionRefresh() {
        if (permissionTask != null) permissionTask.cancel(false);
        long periodSec = permissions.eventDriven ? 2L : 5L;
        permissionTask = auxScheduler.scheduleAtFixedRate(() -> {
            if (stopped) return;
            if (!permissions.eventDriven) markAllPermissionsDirty();
            if (!dirtyPermissions.isEmpty()) {
                for (var it = dirtyPermissions.iterator(); it.hasNext(); ) {
                    UUID id = it.next();
                    it.remove();
                    Player p = Bukkit.getPlayer(id);
                    if (p == null || !p.isOnline()) continue;
                    int dist = permittedDistance(p);
                    int vanilla = Math.max(2, NmsPlatformInfo.sendViewDistance(((CraftPlayer) p).getHandle()));
                    Channel ch = NmsPlatformInfo.channelOf(p);
                    if (ch != null && ch.isActive()) {
                        ch.eventLoop().execute(() -> {
                            PlayerSessionHandler h = sessions.get(ch);
                            if (h != null && !h.isRemoved()) h.updateSessionPermission(dist, vanilla);
                        });
                    }
                }
            }
            var fpCfg = config.farPlayers();
            if (fpCfg.enabled()) {
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (fpCfg.isEnabledIn(p.getWorld().getName())) farPlayers.update(((CraftPlayer) p).getHandle());
                    else farPlayers.remove(p.getUniqueId());
                }
            }
        }, periodSec, periodSec, TimeUnit.SECONDS);
    }

    private int permittedDistance(Player player) {
        int result = 0;
        for (var grant : player.getEffectivePermissions()) {
            if (grant.getValue()) result = Math.max(result, PluginConfig.distanceFor(grant.getPermission()));
        }
        return result == 0 ? config.distance() : result;
    }

    private int compressionThreshold() { return ((CraftServer) Bukkit.getServer()).getServer().getCompressionThreshold(); }
    public boolean isRawMode() { return compressionThreshold() < 0; }

    public String transportMode() {
        String base = isRawMode() ? "raw" : "compressed", proxy = NmsPlatformInfo.proxyLabel();
        return proxy.isEmpty() ? base : base + "/" + proxy;
    }

    private void logProxyCompressionStatus() {
        int threshold = compressionThreshold();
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
        reloadConfig();
        PluginConfig next;
        try { next = PluginConfig.read(getConfig(), loadStripConfig()); }
        catch (IllegalArgumentException e) { sender.sendMessage("Reload failed: " + e.getMessage()); return; }
        boolean resetSynthPool = !next.terrainSynthesis().enabled()
            || (synthWorkers != null && synthWorkerCount != next.terrainSynthesis().workers());
        config = next;
        bedrock = ExternalHooks.Bedrock.create(next.bedrockSkip(), getLogger());
        cache = new FrameCache(next.maxBytes(), next.ttl());
        worldLifecycle.closeAll();
        if (resetSynthPool) shutdownSynthPool();
        worldLifecycle.openAllLoaded();
        scheduler.setDeltaIntervalNs(next.deltaIntervalTicks() * 50_000_000L);
        if (!next.farPlayers().enabled()) {
            farPlayers.clear();
        } else if (!next.farPlayers().disabledWorlds().isEmpty()) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!next.farPlayers().isEnabledIn(p.getWorld().getName())) farPlayers.remove(p.getUniqueId());
            }
        }
        boolean raw = isRawMode();
        globalBucket.updateRate(next.effectiveGlobalRate(raw));
        long playerRate = next.effectivePlayerRate(raw);
        sessions.forEach((ch, h) -> ch.eventLoop().execute(() -> { h.updateRate(playerRate); h.resetObserver(); h.teleport(); }));
        markAllPermissionsDirty();
        sender.sendMessage("SkyHorizons reloaded (distance=" + next.distance() + ", worlds=" + worldLifecycle.count() + ").");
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
        Channel ch = NmsPlatformInfo.channelOf(player);
        if (ch != null) ch.eventLoop().execute(() -> { PlayerSessionHandler h = sessions.get(ch); if (h != null) h.teleport(); });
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
                int count = config.terrainSynthesis().workers();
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

    private static ExecutorService newDaemonPool(int size, String prefix) {
        return newDaemonPool(size, prefix, Thread.NORM_PRIORITY);
    }

    private static ExecutorService newDaemonPool(int size, String prefix, int priority) {
        AtomicInteger counter = new AtomicInteger(1);
        return Executors.newFixedThreadPool(size, r -> {
            Thread t = new Thread(r, prefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            t.setPriority(priority);
            return t;
        });
    }

    private static void shutdownPool(ExecutorService pool) {
        if (pool == null) return;
        pool.shutdownNow();
        try { pool.awaitTermination(2, TimeUnit.SECONDS); }
        catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
