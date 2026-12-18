package dev.skyhorizons;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import dev.skyhorizons.chunk.ChunkFrame;
import dev.skyhorizons.chunk.ChunkSource;
import dev.skyhorizons.chunk.FrameCache;
import dev.skyhorizons.chunk.HorizonCoordinator;
import dev.skyhorizons.command.SkyHorizonsCommand;
import dev.skyhorizons.farplayer.FarPlayerIndex;
import dev.skyhorizons.farplayer.FarPlayerTracker;
import dev.skyhorizons.integration.BedrockDetector;
import dev.skyhorizons.integration.PermissionTracker;
import dev.skyhorizons.listener.HorizonListener;
import dev.skyhorizons.stream.HorizonPacer;
import dev.skyhorizons.stream.NativeBridge;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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

    public boolean isStopped() { return stopped; }
    private PermissionTracker permissions;
    public final Semaphore slots = new Semaphore(256);
    public final Semaphore lightLoads = new Semaphore(2);
    public final LongAdder directSends = new LongAdder();
    public final LongAdder fallbackSends = new LongAdder();
    public final LongAdder airSends = new LongAdder();
    public final LongAdder realSends = new LongAdder();
    public final LongAdder synthGenerated = new LongAdder();
    public final LongAdder wireBytes = new LongAdder();
    private long startedAtNanos;
    public final LongAdder dedupedInvalidates = new LongAdder();
    public final LongAdder suppressedPromotions = new LongAdder();
    public volatile Settings settings;
    public volatile FrameCache cache;
    public volatile HorizonPacer.Budget global;
    public ExecutorService workers, io, synthesizers;
    public HorizonCoordinator coordinator;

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
        int synthCount = Math.min(settings.unloadedChunks().synthesizerWorkers(), Math.max(1, processors - 1));
        synthesizers = new ThreadPoolExecutor(synthCount, synthCount, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(256),
            Thread.ofPlatform().daemon().name("SkyHorizons-synth-", 0)
                .priority(Thread.MIN_PRIORITY).factory());
        coordinator = new HorizonCoordinator(worlds::values, settings.deltaIntervalTicks() * 50_000_000L, getLogger());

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
        if (coordinator != null) { coordinator.close(); coordinator = null; }
        if (permissions != null) permissions.close();
        permissionDirty.clear();
        farPlayers.clear();
        bridges.forEach((channel, bridge) -> channel.eventLoop().execute(bridge::detach));
        bridges.clear();
        worlds.values().forEach(ChunkSource::close);
        worlds.clear();
        if (workers != null) {
            workers.shutdownNow();
            try {
                workers.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (synthesizers != null) {
            synthesizers.shutdownNow();
            try {
                synthesizers.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (io != null) io.shutdownNow();
        ChunkFrame.closeCompressors();
    }

    private void scheduleDeltaFlush() {
        if (coordinator != null) {
            coordinator.setDeltaIntervalNs(settings.deltaIntervalTicks() * 50_000_000L);
        }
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
                + (source.encoder.hasAntiXray() ? " (anti-xray active)" : "")
                + (source.synthesizerStrategy() != dev.skyhorizons.chunk.synth.ChunkSynthesizer.Strategy.DISABLED
                    ? " (unloaded=" + settings.unloadedChunks().mode().name().toLowerCase()
                      + ", synth=" + source.synthesizerStrategy().name() + ")"
                    : ""));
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
        final ServerPlayer handle = ((CraftPlayer) player).getHandle();
        final ServerLevel initialLevel = handle.level();
        final ChunkSource initialSource = worlds.get(initialLevel);
        final int initialDistance = permitted(player);
        final int initialVanilla = Math.max(2, PlatformHooks.get().getSendViewDistance(handle));
        final double initX = handle.getX(), initY = handle.getY(), initZ = handle.getZ();
        dirtyFlag.set(false);
        if (settings.farPlayers().enabled()) {
            farPlayers.update(handle);
        }
        channel.eventLoop().execute(() -> {
            attachChannel(channel);
            var bridge = bridges.get(channel);
            if (bridge != null) {
                bridge.joined();
                bridge.bindSession(uuid, handle.getId(), initialLevel, initialSource, initX, initY, initZ, initialDistance, initialVanilla);
            }
        });
        // Adaptive entity sampler: 5-tick fast path when far-players enabled, 20-tick low-frequency path when disabled.
        // Skips disabled worlds and single-player servers with zero allocations; slow attributes run every slow-sample-ticks.
        final int periodTicks = settings.farPlayers().enabled() ? FarPlayerTracker.TIER1_TICKS : 20;
        final int permModulo = Math.max(1, 250 / periodTicks);
        player.getScheduler().runAtFixedRate(this, new java.util.function.Consumer<ScheduledTask>() {
            int permTicks = Math.floorMod(uuid.hashCode(), permModulo);
            int slowTicks = 0;
            int lastDistance = initialDistance;
            int lastVanilla = initialVanilla;
            NativeBridge cachedBridge;

            @Override
            public void accept(ScheduledTask task) {
                if (!channel.isActive()) {
                    permissionDirty.remove(uuid, dirtyFlag);
                    farPlayers.remove(uuid);
                    task.cancel();
                    return;
                }
                var fp = settings.farPlayers();
                if (fp.enabled()) {
                    if (!worlds.containsKey(handle.level())) {
                        farPlayers.remove(uuid);
                    } else if (bridges.size() > 1) {
                        boolean sampleSlow = false;
                        if (slowTicks <= 0) {
                            sampleSlow = true;
                            slowTicks = fp.slowSampleTicks();
                        }
                        slowTicks -= periodTicks;
                        farPlayers.update(handle, sampleSlow);
                    }
                }
                if ((dirtyFlag.get() && dirtyFlag.getAndSet(false)) || (!permissions.eventDriven() && ++permTicks % permModulo == 0)) {
                    int dist = permitted(player);
                    int van = Math.max(2, PlatformHooks.get().getSendViewDistance(handle));
                    if (dist != lastDistance || van != lastVanilla) {
                        lastDistance = dist;
                        lastVanilla = van;
                        var bridge = cachedBridge;
                        if (bridge == null || bridge.isRemoved()) bridge = cachedBridge = bridges.get(channel);
                        if (bridge != null) bridge.updateSessionPermission(dist, van);
                    }
                }
            }
        }, () -> {
            permissionDirty.remove(uuid, dirtyFlag);
            farPlayers.remove(uuid);
        }, periodTicks, periodTicks);
    }

    public void onPlayerChangedWorld(Player player) {
        Channel channel = channelOf(player);
        if (channel == null || !channel.isActive()) return;
        ServerPlayer handle = ((CraftPlayer) player).getHandle();
        ServerLevel level = handle.level();
        ChunkSource source = worlds.get(level);
        int dist = permitted(player);
        int vanilla = Math.max(2, PlatformHooks.get().getSendViewDistance(handle));
        double px = handle.getX(), py = handle.getY(), pz = handle.getZ();
        if (settings.farPlayers().enabled()) {
            farPlayers.update(handle);
        }
        channel.eventLoop().execute(() -> {
            var bridge = bridges.get(channel);
            if (bridge != null && !bridge.isRemoved()) {
                bridge.updateSessionWorld(level, source, px, py, pz, dist, vanilla);
            }
        });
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
