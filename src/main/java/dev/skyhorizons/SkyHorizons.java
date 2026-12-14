package dev.skyhorizons;

import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.connection.PaperCommonConnection;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import ca.spottedleaf.moonrise.common.PlatformHooks;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.world.*;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import java.util.logging.Level;

public final class SkyHorizons extends JavaPlugin implements Listener {
    private static volatile SkyHorizons instance;

    private final Map<ServerLevel, ChunkSource> worlds = new ConcurrentHashMap<>();
    private final Map<Channel, NativeBridge> bridges = new ConcurrentHashMap<>();
    private final Map<UUID, AtomicBoolean> permissionDirty = new ConcurrentHashMap<>();
    final FarPlayerIndex farPlayers = new FarPlayerIndex();
    private volatile Predicate<UUID> bedrock = id -> false;
    private volatile boolean stopped;
    private PermissionTracker permissions;
    private ScheduledTask deltaTask;
    final Semaphore slots = new Semaphore(256);
    final LongAdder directSends = new LongAdder();
    final LongAdder fallbackSends = new LongAdder();
    final LongAdder airSends = new LongAdder();
    final LongAdder realSends = new LongAdder();
    final LongAdder wireBytes = new LongAdder();
    private long startedAtNanos;
    final LongAdder dedupedInvalidates = new LongAdder();
    final LongAdder suppressedPromotions = new LongAdder();
    volatile Settings settings;
    volatile FrameCache cache;
    volatile HorizonPacer.Budget global;
    ExecutorService workers, io;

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

    @Override public void onEnable() {
        instance = this;
        startedAtNanos = System.nanoTime();
        saveDefaultConfig();
        settings = Settings.read(getConfig());
        refreshBedrockDetector();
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
        registerCommands();
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getWorlds().forEach(this::open);
        scheduleDeltaFlush();
        logProxyCompressionStatus();
        for (Player player : Bukkit.getOnlinePlayers()) player.getScheduler().run(this, task -> start(player), null);
    }

    @Override public void onDisable() {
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

    private void refreshBedrockDetector() {
        if (settings.bedrockSkip()) {
            bedrock = detector("org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer")
                .or(detector("org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"));
        } else {
            bedrock = id -> false;
        }
    }

    private void markPermissionDirty(UUID uuid) {
        var flag = permissionDirty.get(uuid);
        if (flag != null) flag.set(true);
    }

    private void markAllPermissionsDirty() {
        for (var flag : permissionDirty.values()) flag.set(true);
    }

    private void open(World world) {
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

    boolean enabledDimension(ResourceKey<?> dimension) {
        for (var source : worlds.values()) if (source.level.dimension().equals(dimension)) return true;
        return false;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals("LuckPerms") && permissions != null) {
            permissions.refreshProvider(true);
            markAllPermissionsDirty();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals("LuckPerms") && permissions != null) {
            permissions.refreshProvider(false);
            markAllPermissionsDirty();
        }
    }

    @EventHandler public void onWorldLoad(WorldLoadEvent event) { open(event.getWorld()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        farPlayers.clearWorld(event.getWorld().getUID());
        var source = worlds.remove(((CraftWorld) event.getWorld()).getHandle());
        if (source != null) source.close();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        farPlayers.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (!(event.getEntity() instanceof Player hidden)) return;
        var bridge = bridges.get(channel(event.getPlayer()));
        if (bridge != null) bridge.farPlayers.setHidden(hidden.getUniqueId(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (!(event.getEntity() instanceof Player shown)) return;
        var bridge = bridges.get(channel(event.getPlayer()));
        if (bridge != null) bridge.farPlayers.setHidden(shown.getUniqueId(), false);
    }

    private Predicate<UUID> detector(String name, String instanceMethod, String method) {
        try {
            var type = Class.forName(name);
            var api = type.getMethod(instanceMethod).invoke(null);
            var test = MethodHandles.publicLookup().unreflect(type.getMethod(method, UUID.class))
                .bindTo(api).asType(MethodType.methodType(boolean.class, UUID.class));
            return uuid -> {
                try {
                    return (boolean) test.invokeExact(uuid);
                } catch (Error e) {
                    throw e;
                } catch (Throwable e) {
                    getLogger().warning("Cannot check Bedrock player, keeping native distance: " + e);
                    return true;
                }
            };
        } catch (ClassNotFoundException absent) {
            return id -> false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            getLogger().warning("Cannot initialize " + name + ", keeping native distance: " + e);
            return id -> true;
        }
    }

    static boolean isFakeChannel(Channel channel) {
        if (channel == null || channel instanceof EmbeddedChannel) return true;
        String name = channel.getClass().getSimpleName();
        return "FakeChannel".equals(name) || "SpoofedChannel".equals(name);
    }

    private void attach(Channel channel) {
        if (stopped || isFakeChannel(channel) || !channel.isActive()
            || channel.pipeline().get(NativeBridge.NAME) != null
            || channel.pipeline().get("packet_handler") == null) return;
        var bridge = new NativeBridge(this);
        channel.pipeline().addBefore("packet_handler", NativeBridge.NAME, bridge);
        bridges.put(channel, bridge);
        channel.closeFuture().addListener(f -> bridges.remove(channel, bridge));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void configure(PlayerConnectionInitialConfigureEvent event) {
        var connection = event.getConnection();
        UUID id = connection.getProfile().getId();
        if ((id != null && bedrock.test(id)) || !(connection instanceof PaperCommonConnection<?> paper)) return;
        try {
            var channel = PacketAccess.channel(paper);
            channel.eventLoop().execute(() -> attach(channel));
        } catch (ReflectiveOperationException | LinkageError e) {
            getLogger().warning("Attaching after login: " + e);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) { start(event.getPlayer()); }

    private static Channel channel(Player player) {
        return ((CraftPlayer) player).getHandle().connection.connection.channel;
    }

    private void start(Player player) {
        var channel = channel(player);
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
            attach(channel);
            var bridge = bridges.get(channel);
            if (bridge != null) bridge.joined();
        });
        final ServerPlayer handle = ((CraftPlayer) player).getHandle();
        player.getScheduler().runAtFixedRate(this, new java.util.function.Consumer<ScheduledTask>() {
            int distance;
            int ticks = Math.floorMod(uuid.hashCode(), 100);
            long farTick = Math.floorMod(uuid.hashCode(), FarPlayerTracker.TIER1_TICKS);
            ServerLevel lastLevel;
            double lastX, lastZ;
            boolean hasLast;

            @Override public void accept(ScheduledTask task) {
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
                int dir = (!hasLast || worldChanged) ? 0 : ChunkOrder.direction(px - lastX, pz - lastZ);
                lastLevel = level;
                lastX = px;
                lastZ = pz;
                hasLast = true;
                var source = worlds.get(level);
                int x = Mth.floor(px) >> 4, z = Mth.floor(pz) >> 4;
                int target = Math.min(distance, Math.max(2, handle.requestedViewDistance()));
                int vanilla = Math.max(2, PlatformHooks.get().getSendViewDistance(handle));

                Settings.FarPlayers fpConfig = settings.farPlayers();
                long currentFarTick = ++farTick;
                boolean runFar = fpConfig.enabled() && (currentFarTick % FarPlayerTracker.TIER1_TICKS == 0);
                if (runFar) {
                    farPlayers.update(handle);
                }

                var current = bridges.get(channel);
                boolean runChunks = current == null
                    || !current.canSkipTick(source, x, z, target, vanilla, System.nanoTime());
                if (!runChunks && !runFar) {
                    return;
                }
                UUID worldUid = source == null ? null : level.uuid;
                channel.eventLoop().execute(() -> {
                    var bridge = bridges.get(channel);
                    if (stopped || bridge == null) return;
                    if (runChunks) bridge.tick(source, x, z, target, vanilla, dir);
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

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() == event.getTo().getWorld()) return;
        var channel = channel(event.getPlayer());
        channel.eventLoop().execute(() -> {
            var bridge = bridges.get(channel);
            if (bridge != null) bridge.teleport();
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void load(ChunkLoadEvent event) { calibrate(event.getChunk()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void unload(ChunkUnloadEvent event) { calibrate(event.getChunk()); }

    private void calibrate(Chunk chunk) {
        var source = worlds.get(((CraftWorld) chunk.getWorld()).getHandle());
        if (source == null) return;
        int x = chunk.getX(), z = chunk.getZ();
        var loaded = source.level.moonrise$getFullChunkIfLoaded(x, z);
        source.changed(x, z, true, loaded == null || !SkyChunkEncoder.allAir(loaded));
    }

    private void dirty(Block block) {
        var source = worlds.get(((CraftWorld) block.getWorld()).getHandle());
        if (source != null) source.changed(block.getX() >> 4, block.getZ() >> 4, false, true);
    }

    private void invalidateBlocks(World world, List<Block> blocks) {
        var source = worlds.get(((CraftWorld) world).getHandle());
        if (source == null || blocks.isEmpty()) return;
        var seen = new LongOpenHashSet();
        for (Block block : blocks) {
            int cx = block.getX() >> 4, cz = block.getZ() >> 4;
            if (seen.add(HorizonPacer.key(cx, cz))) source.invalidate(cx, cz);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) multi.getReplacedBlockStates().forEach(s -> dirty(s.getBlock()));
        else dirty(event.getBlock());
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void broken(BlockBreakEvent event) { dirty(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void sign(SignChangeEvent event) { dirty(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void fill(PlayerBucketFillEvent event) { dirty(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void empty(PlayerBucketEmptyEvent event) { dirty(event.getBlock()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void grow(StructureGrowEvent event) { event.getBlocks().forEach(s -> dirty(s.getBlock())); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockExplode(BlockExplodeEvent event) { invalidateBlocks(event.getBlock().getWorld(), event.blockList()); }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void entityExplode(EntityExplodeEvent event) { invalidateBlocks(event.getLocation().getWorld(), event.blockList()); }

    private void registerCommands() {
        var pm = Bukkit.getPluginManager();
        if (pm.getPermission("skyhorizons.admin") == null) {
            pm.addPermission(new Permission("skyhorizons.admin",
                "Access /skyhorizons stats, reload, and refresh", PermissionDefault.OP));
        }
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            var root = Commands.literal("skyhorizons")
                .requires(src -> src.getSender().hasPermission("skyhorizons.admin"))
                .executes(ctx -> {
                    sendStats(ctx.getSource().getSender());
                    return Command.SINGLE_SUCCESS;
                })
                .then(Commands.literal("stats")
                    .executes(ctx -> {
                        sendStats(ctx.getSource().getSender());
                        return Command.SINGLE_SUCCESS;
                    })
                    .then(Commands.literal("players").executes(ctx -> {
                        sendPlayerStatsList(ctx.getSource().getSender());
                        return Command.SINGLE_SUCCESS;
                    }))
                    .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            String prefix = builder.getRemainingLowerCase();
                            if ("players".startsWith(prefix)) builder.suggest("players");
                            for (Player p : Bukkit.getOnlinePlayers()) {
                                if (p.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                                    builder.suggest(p.getName());
                                }
                            }
                            return builder.buildFuture();
                        })
                        .executes(ctx -> {
                            sendSinglePlayerStats(ctx.getSource().getSender(),
                                StringArgumentType.getString(ctx, "player"));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(Commands.literal("reload").executes(ctx -> {
                    reloadConfigCommand(ctx.getSource().getSender());
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("refresh").executes(ctx -> {
                    refreshCommand(ctx.getSource().getSender());
                    return Command.SINGLE_SUCCESS;
                }))
                .build();
            event.registrar().register(root, "Inspect, reload, or refresh SkyHorizons", List.of("sh"));
        });
    }

    private StatsFormatter.WorldSummary collectWorlds() {
        List<String> active = new ArrayList<>();
        List<String> disabled = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            var src = worlds.get(((CraftWorld) w).getHandle());
            if (src != null) {
                active.add(w.getName() + (src.encoder.hasAntiXray() ? " (anti-xray)" : ""));
            } else {
                disabled.add(w.getName());
            }
        }
        return new StatsFormatter.WorldSummary(active, disabled);
    }

    private List<StatsFormatter.PlayerSnapshot> collectPlayerSnapshots() {
        List<StatsFormatter.PlayerSnapshot> list = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            var bridge = bridges.get(channel(p));
            if (bridge != null) list.add(bridge.snapshot(p.getName()));
        }
        return list;
    }

    private void sendStats(CommandSender sender) {
        var c = cache;
        var cfg = settings;
        boolean raw = isRawMode();
        var players = collectPlayerSnapshots();
        int totalQueued = 0, congested = 0, totalReplicas = 0;
        for (var ps : players) {
            totalQueued += ps.queue();
            totalReplicas += ps.farReplicas();
            if (ps.fallback()) congested++;
        }
        long uptimeSec = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000_000L);
        var snap = new StatsFormatter.GlobalSnapshot(
            uptimeSec,
            transportMode(),
            cfg.distance(),
            cfg.effectivePlayerRate(raw),
            cfg.effectiveGlobalRate(raw),
            permissions.eventDriven(),
            collectWorlds(),
            c.usedBytes(),
            c.limitBytes(),
            c.size(),
            c.hits(),
            c.misses(),
            256 - slots.availablePermits(),
            256,
            realSends.sum(),
            airSends.sum(),
            directSends.sum(),
            fallbackSends.sum(),
            wireBytes.sum(),
            dedupedInvalidates.sum(),
            suppressedPromotions.sum(),
            players.size(),
            totalQueued,
            congested,
            cfg.farPlayers().enabled(),
            farPlayers.size(),
            totalReplicas
        );
        for (Component line : StatsFormatter.formatOverview(snap)) sender.sendMessage(line);
    }

    private void sendPlayerStatsList(CommandSender sender) {
        for (Component line : StatsFormatter.formatPlayers(collectPlayerSnapshots())) sender.sendMessage(line);
    }

    private void sendSinglePlayerStats(CommandSender sender, String name) {
        Player target = Bukkit.getPlayerExact(name);
        if (target == null) {
            sender.sendMessage(Component.text("SkyHorizons: player '" + name + "' is not online.", NamedTextColor.RED));
            return;
        }
        var ch = channel(target);
        var bridge = bridges.get(ch);
        if (bridge == null) {
            String reason = bedrock.test(target.getUniqueId()) ? "Bedrock player skipped"
                : isFakeChannel(ch) ? "fake/embedded channel skipped" : "not attached";
            sender.sendMessage(Component.text("SkyHorizons: " + target.getName()
                + " has no active horizon session (" + reason + ").", NamedTextColor.YELLOW));
            return;
        }
        sender.sendMessage(StatsFormatter.formatPlayerLine(bridge.snapshot(target.getName())));
    }

    private int compressionThreshold() {
        return ((CraftServer) Bukkit.getServer()).getServer().getCompressionThreshold();
    }

    boolean isRawMode() {
        return compressionThreshold() < 0;
    }

    private String transportMode() {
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

    private void reloadConfigCommand(CommandSender sender) {
        reloadConfig();
        Settings next;
        try {
            next = Settings.read(getConfig());
        } catch (IllegalArgumentException e) {
            sender.sendMessage("Reload failed: " + e.getMessage());
            return;
        }
        settings = next;
        refreshBedrockDetector();
        cache = new FrameCache(next.maxBytes(), next.ttl());
        worlds.values().forEach(ChunkSource::close);
        worlds.clear();
        Bukkit.getWorlds().forEach(this::open);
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

    private void refreshCommand(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            worlds.values().forEach(ChunkSource::invalidateAll);
            bridges.forEach((ch, bridge) -> ch.eventLoop().execute(bridge::teleport));
            sender.sendMessage("Refreshed all worlds.");
            return;
        }
        var source = worlds.get(((CraftPlayer) player).getHandle().level());
        if (source != null) source.invalidateAll();
        var ch = channel(player);
        ch.eventLoop().execute(() -> {
            var bridge = bridges.get(ch);
            if (bridge != null) bridge.teleport();
        });
        sender.sendMessage("Refreshed your horizon view.");
    }
}
