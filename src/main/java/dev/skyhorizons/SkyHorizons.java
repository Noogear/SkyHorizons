package dev.skyhorizons;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.chunk.FrameCache;
import dev.skyhorizons.command.SkyHorizonsCommand;
import dev.skyhorizons.farplayer.FarPlayerIndex;
import dev.skyhorizons.farplayer.FarPlayerTracker;
import dev.skyhorizons.integration.BedrockDetector;
import dev.skyhorizons.integration.PermissionTracker;
import dev.skyhorizons.listener.HorizonListener;
import dev.skyhorizons.stream.ChunkOrder;
import dev.skyhorizons.stream.HorizonPacer;
import dev.skyhorizons.stream.NativeBridge;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.logging.Level;

public final class SkyHorizons extends JavaPlugin {
    private static volatile SkyHorizons instance;

    private final Map<ServerLevel, ChunkSource> worlds = new ConcurrentHashMap<>();
    private final Map<Channel, NativeBridge> bridges = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicBoolean> permissionDirty = new ConcurrentHashMap<>();
    public final FarPlayerIndex farPlayers = new FarPlayerIndex();
    private volatile Predicate<UUID> bedrock = id -> false;
    private volatile boolean stopped;
    private PermissionTracker permissions;
    private ScheduledTask deltaTask;
    public final Semaphore slots = new Semaphore(256);
    public final LongAdder directSends = new LongAdder();
    public final LongAdder fallbackSends = new LongAdder();
    public final LongAdder airSends = new LongAdder();
    public final LongAdder realSends = new LongAdder();
    public final LongAdder wireBytes = new LongAdder();
    private long startedAtNanos;
    public final LongAdder dedupedInvalidates = new LongAdder();
    public final LongAdder suppressedPromotions = new LongAdder();
    public volatile Settings settings;
    public volatile FrameCache cache;
    public volatile HorizonPacer.Budget global;
    public ExecutorService workers, io;

    // Public API for skyblock plugins / FAWE scripts to force immediate refresh of modified chunks.
    public static void invalidate(World world, int chunkX, int chunkZ) {
        SkyHorizons plugin = instance;
        if (plugin == null || plugin.stopped || world == null) return;
        var source = plugin.worlds.get(((CraftWorld) world).getHandle());
        if (source != null) source.invalidate(chunkX, chunkZ);
    }

    public static void invalidate(World world) {
        SkyHorizons plugin = instance;
        if (plugin == null || plugin.stopped || world == null) return;
        var source = plugin.worlds.get(((CraftWorld) world).getHandle());
        if (source != null) source.invalidateAll();
    }

    @Override
    public void onEnable() {
        instance = this;
        startedAtNanos = System.nanoTime();
        saveDefaultConfig();
        settings = Settings.read(getConfig(), loadStripConfig());
        bedrock = BedrockDetector.create(settings.bedrockSkip(), getLogger());
        cache = new FrameCache(settings.maxBytes(), settings.ttl());
        global = new HorizonPacer.Budget(settings.effectiveGlobalRate(isRawMode()));

        int configuredWorkers = settings.workers();
        int processors = Runtime.getRuntime().availableProcessors();
        int workerCount = Math.min(configuredWorkers, Math.max(1, processors - 1));
        if (workerCount < configuredWorkers) {
            getLogger().info("Clamped encoder workers from " + configuredWorkers + " to " + workerCount
                + " (" + processors + " available processors)");
        }
        workers = new ThreadPoolExecutor(workerCount, workerCount, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(512),
            Thread.ofPlatform().daemon().name("SkyHorizons-encoder-", 0)
                .priority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1)).factory());
        io = Executors.newVirtualThreadPerTaskExecutor();

        permissions = new PermissionTracker(this, this::markPermissionDirty, this::markAllPermissionsDirty);
        permissions.refreshProvider(Bukkit.getPluginManager().isPluginEnabled("LuckPerms"));

        new SkyHorizonsCommand(this).register();
        Bukkit.getPluginManager().registerEvents(new HorizonListener(this), this);
        Bukkit.getWorlds().forEach(this::openWorld);
        scheduleDeltaFlush();
        logProxyCompressionStatus();
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().run(this, task -> startPlayer(player), null);
        }
    }

    @Override
    public void onDisable() {
        stopped = true;
        instance = null;
        if (deltaTask != null) { deltaTask.cancel(); deltaTask = null; }
        if (permissions != null) permissions.close();
        permissionDirty.clear();
        farPlayers.clear();
        bridges.forEach((channel, bridge) -> channel.eventLoop().execute(bridge::detach));
        bridges.clear();
        worlds.values().forEach(ChunkSource::close);
        worlds.clear();
        if (workers != null) workers.shutdownNow();
        if (io != null) io.shutdownNow();
        ChunkFrame.closeCompressors();
    }

    private void scheduleDeltaFlush() {
        if (deltaTask != null) {
            deltaTask.cancel();
            deltaTask = null;
        }
        int interval = settings.deltaIntervalTicks();
        if (interval <= 0) return;
        deltaTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            for (var source : worlds.values()) source.flushDeltas();
        }, interval, interval);
    }

    public void onLuckPermsStateChanged(boolean available) {
        if (permissions != null) {
            permissions.refreshProvider(available);
            markAllPermissionsDirty();
        }
    }

    public boolean isPermissionEventDriven() {
        return permissions != null && permissions.eventDriven();
    }

    private void markPermissionDirty(UUID uuid) {
        var flag = permissionDirty.get(uuid);
        if (flag != null) flag.set(true);
    }

    private void markAllPermissionsDirty() {
        for (var flag : permissionDirty.values()) flag.set(true);
    }

    public boolean isBedrock(UUID uuid) {
        return bedrock.test(uuid);
    }

    public long uptimeSeconds() {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000_000L);
    }

    public ChunkSource worldSource(ServerLevel level) {
        return worlds.get(level);
    }

    public NativeBridge bridgeOf(Channel channel) {
        return bridges.get(channel);
    }

    public NativeBridge bridgeOf(Player player) {
        var ch = channelOf(player);
        return ch == null ? null : bridges.get(ch);
    }

    public static Channel channelOf(Player player) {
        var conn = ((CraftPlayer) player).getHandle().connection;
        return conn == null ? null : conn.connection.channel;
    }

    public static boolean isFakeChannel(Channel channel) {
        if (channel == null || channel instanceof EmbeddedChannel) return true;
        String name = channel.getClass().getSimpleName();
        return "FakeChannel".equals(name) || "SpoofedChannel".equals(name);
    }

    public void openWorld(World world) {
        if (settings.disabled().contains(world.getName())) return;
        var craft = (CraftWorld) world;
        try {
            var source = worlds.computeIfAbsent(craft.getHandle(), w -> {
                try {
                    return new ChunkSource(this, craft);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
            getLogger().info("Horizon ready in " + world.getName()
                + (source.encoder.hasAntiXray() ? " (anti-xray active)" : ""));
        } catch (RuntimeException | LinkageError e) {
            getLogger().log(Level.SEVERE, "Native view only in " + world.getName(), e);
        }
    }

    public void closeWorld(World world) {
        farPlayers.clearWorld(world.getUID());
        var source = worlds.remove(((CraftWorld) world).getHandle());
        if (source != null) source.close();
    }

    public boolean enabledDimension(ResourceKey<?> dimension) {
        for (var source : worlds.values()) if (source.level.dimension().equals(dimension)) return true;
        return false;
    }

    public void attachChannel(Channel channel) {
        if (stopped || isFakeChannel(channel) || !channel.isActive()
            || channel.pipeline().get(NativeBridge.NAME) != null
            || channel.pipeline().get("packet_handler") == null) return;
        var bridge = new NativeBridge(this);
        channel.pipeline().addBefore("packet_handler", NativeBridge.NAME, bridge);
        bridges.put(channel, bridge);
        channel.closeFuture().addListener(f -> bridges.remove(channel, bridge));
    }

    public void startPlayer(Player player) {
        var channel = channelOf(player);
        if (isFakeChannel(channel)) return;
        UUID uuid = player.getUniqueId();
        if (bedrock.test(uuid)) {
            permissionDirty.remove(uuid);
            channel.eventLoop().execute(() -> {
                var bridge = bridges.remove(channel);
                if (bridge != null) bridge.detach();
            });
            return;
        }
        var dirtyFlag = new AtomicBoolean(true);
        permissionDirty.put(uuid, dirtyFlag);
        channel.closeFuture().addListener(f -> permissionDirty.remove(uuid, dirtyFlag));
        channel.eventLoop().execute(() -> {
            attachChannel(channel);
            var bridge = bridges.get(channel);
            if (bridge != null) bridge.joined();
        });
        final ServerPlayer handle = ((CraftPlayer) player).getHandle();
        player.getScheduler().runAtFixedRate(this, new java.util.function.Consumer<ScheduledTask>() {
            int distance;
            int ticks = Math.floorMod(uuid.hashCode(), 100);
            long farTick = Math.floorMod(uuid.hashCode(), FarPlayerTracker.TIER1_TICKS);
            ServerLevel lastLevel;
            ChunkSource cachedSource;
            NativeBridge cachedBridge;
            int lastTrackRange = -1;
            int lastVanilla = -1;
            double lastX, lastZ;
            boolean hasLast;

            @Override
            public void accept(ScheduledTask task) {
                if (!channel.isActive()) {
                    permissionDirty.remove(uuid, dirtyFlag);
                    farPlayers.remove(uuid);
                    task.cancel();
                    return;
                }
                ServerLevel level = handle.level();
                boolean worldChanged = level != lastLevel;
                if (dirtyFlag.getAndSet(false) || worldChanged
                    || (!permissions.eventDriven() && ++ticks % 100 == 0)) {
                    distance = permitted(player);
                }
                double px = handle.getX(), pz = handle.getZ();
                double dx = px - lastX, dz = pz - lastZ;
                boolean hadLast = hasLast;
                lastLevel = level;
                lastX = px;
                lastZ = pz;
                hasLast = true;
                var source = cachedSource;
                if (worldChanged || source == null || source.closed) {
                    source = cachedSource = worlds.get(level);
                }
                int x = Mth.floor(px) >> 4, z = Mth.floor(pz) >> 4;
                int target = Math.min(distance, Math.max(2, handle.requestedViewDistance()));
                int vanilla = Math.max(2, PlatformHooks.get().getSendViewDistance(handle));

                Settings.FarPlayers fpConfig = settings.farPlayers();
                long currentFarTick = ++farTick;
                boolean runFar = fpConfig.enabled() && (currentFarTick % FarPlayerTracker.TIER1_TICKS == 0);
                if (runFar) {
                    farPlayers.update(handle);
                }

                var current = cachedBridge;
                if (current == null || current.isRemoved()) {
                    current = cachedBridge = bridges.get(channel);
                }
                boolean runChunks = current == null
                    || !current.canSkipTick(source, x, z, target, vanilla);
                if (!runChunks && !runFar) {
                    return;
                }
                int dir = (!runChunks || !hadLast || worldChanged) ? 0 : ChunkOrder.direction(dx, dz);
                final var activeSource = source;
                final var activeBridge = current;
                int trackRange = activeSource == null ? 0 : activeSource.playerTrackingRange;
                boolean trackChanged = activeBridge != null && (trackRange != lastTrackRange || vanilla != lastVanilla);
                if (trackChanged) {
                    lastTrackRange = trackRange;
                    lastVanilla = vanilla;
                }
                UUID worldUid = activeSource == null ? null : level.uuid;
                channel.eventLoop().execute(() -> {
                    var bridge = activeBridge != null ? activeBridge : bridges.get(channel);
                    if (stopped || bridge == null || bridge.isRemoved()) return;
                    if (trackChanged) bridge.updateFarTrackingRange(trackRange, vanilla);
                    if (runChunks) bridge.tick(activeSource, x, z, target, vanilla, dir);
                    if (runFar) bridge.tickFarPlayers(farPlayers, uuid, worldUid, px, pz, target, currentFarTick, fpConfig);
                });
            }
        }, () -> {
            permissionDirty.remove(uuid, dirtyFlag);
            farPlayers.remove(uuid);
        }, 1, 1);
    }

    private int permitted(Player player) {
        int result = 0;
        for (var grant : player.getEffectivePermissions()) {
            if (grant.getValue()) result = Math.max(result, Settings.distanceFor(grant.getPermission()));
        }
        return result == 0 ? settings.distance() : result;
    }

    private int compressionThreshold() {
        return ((CraftServer) Bukkit.getServer()).getServer().getCompressionThreshold();
    }

    public boolean isRawMode() {
        return compressionThreshold() < 0;
    }

    public String transportMode() {
        String base = compressionThreshold() < 0 ? "raw" : "compressed";
        String proxy = Settings.proxyLabel();
        return proxy.isEmpty() ? base : base + "/" + proxy;
    }

    private void logProxyCompressionStatus() {
        int threshold = compressionThreshold();
        if (Settings.isVelocityProxy()) {
            if (threshold < 0) {
                getLogger().info("Velocity proxy detected (network-compression-threshold=-1); raw pre-serialized direct path enabled.");
            } else {
                getLogger().warning("Velocity proxy detected with backend compression enabled (threshold=" + threshold
                    + "); consider setting network-compression-threshold=-1 in server.properties to avoid double compression.");
            }
        } else if (Settings.isBungeeProxy() && threshold < 0) {
            getLogger().info("BungeeCord proxy detected (network-compression-threshold=-1); raw pre-serialized direct path enabled.");
        }
    }

    private FileConfiguration loadStripConfig() {
        File file = new File(getDataFolder(), "strip.yml");
        if (!file.exists()) saveResource("strip.yml", false);
        return YamlConfiguration.loadConfiguration(file);
    }

    public void reloadFromCommand(CommandSender sender) {
        reloadConfig();
        Settings next;
        try {
            next = Settings.read(getConfig(), loadStripConfig());
        } catch (IllegalArgumentException e) {
            sender.sendMessage("Reload failed: " + e.getMessage());
            return;
        }
        settings = next;
        bedrock = BedrockDetector.create(next.bedrockSkip(), getLogger());
        cache = new FrameCache(next.maxBytes(), next.ttl());
        worlds.values().forEach(ChunkSource::close);
        worlds.clear();
        Bukkit.getWorlds().forEach(this::openWorld);
        scheduleDeltaFlush();
        if (!next.farPlayers().enabled()) farPlayers.clear();
        boolean raw = isRawMode();
        global = new HorizonPacer.Budget(next.effectiveGlobalRate(raw));
        long rate = next.effectivePlayerRate(raw);
        bridges.forEach((ch, bridge) -> ch.eventLoop().execute(() -> {
            bridge.updateRate(rate);
            bridge.resetFarPlayers();
            bridge.teleport();
        }));
        markAllPermissionsDirty();
        sender.sendMessage("SkyHorizons reloaded (distance=" + next.distance() + ", worlds=" + worlds.size() + ").");
    }

    public void refreshFromCommand(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            worlds.values().forEach(ChunkSource::invalidateAll);
            bridges.forEach((ch, bridge) -> ch.eventLoop().execute(bridge::teleport));
            sender.sendMessage("Refreshed all worlds.");
            return;
        }
        var source = worlds.get(((CraftPlayer) player).getHandle().level());
        if (source != null) source.invalidateAll();
        var ch = channelOf(player);
        if (ch == null) return;
        ch.eventLoop().execute(() -> {
            var bridge = bridges.get(ch);
            if (bridge != null) bridge.teleport();
        });
        sender.sendMessage("Refreshed your horizon view.");
    }
}
