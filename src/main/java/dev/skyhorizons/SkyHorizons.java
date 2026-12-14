package dev.skyhorizons;

import io.netty.channel.Channel;
import io.papermc.paper.connection.PaperCommonConnection;
import io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent;
import net.minecraft.resources.ResourceKey;
import org.bukkit.*;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.*;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.function.Predicate;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class SkyHorizons extends JavaPlugin implements Listener {
    private final Map<World, ChunkSource> worlds = new ConcurrentHashMap<>();
    private final Map<Channel, NativeBridge> bridges = new ConcurrentHashMap<>();
    private Predicate<UUID> bedrock = id -> false;
    private volatile boolean stopped;
    final Semaphore slots = new Semaphore(256);
    Settings settings;
    FrameCache cache;
    HorizonPacer.Budget global;
    ExecutorService workers, io;

    @Override public void onEnable() {
        saveDefaultConfig();
        settings = Settings.read(getConfig());
        if (settings.bedrockSkip()) {
            bedrock = detector("org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer")
                .or(detector("org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"));
        }
        cache = new FrameCache(settings.maxBytes(), settings.ttl(), settings.cooldown());
        global = new HorizonPacer.Budget(settings.globalRate());
        workers = Executors.newFixedThreadPool(settings.workers(), Thread.ofPlatform().daemon()
            .name("SkyHorizons-encoder-", 0).priority(Thread.NORM_PRIORITY - 1).factory());
        io = Executors.newVirtualThreadPerTaskExecutor();
        Bukkit.getPluginManager().registerEvents(this, this);
        Bukkit.getWorlds().forEach(this::open);
        for (Player player : Bukkit.getOnlinePlayers()) player.getScheduler().run(this, task -> start(player), null);
    }

    @Override public void onDisable() {
        stopped = true;
        bridges.forEach((channel, bridge) -> channel.eventLoop().execute(bridge::detach));
        bridges.clear();
        worlds.values().forEach(ChunkSource::close);
        worlds.clear();
        if (workers != null) workers.shutdownNow();
        if (io != null) io.shutdownNow();
    }

    private void open(World world) {
        if (settings.disabled().contains(world.getName())) return;
        var craft = (CraftWorld) world;
        try {
            if (craft.getHandle().paperConfig().anticheat.antiXray.enabled) {
                getLogger().warning("Native view only in " + world.getName() + " because Anti-Xray is enabled");
                return;
            }
            worlds.computeIfAbsent(world, w -> {
                try {
                    return new ChunkSource(this, craft);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            });
            getLogger().info("Horizon ready in " + world.getName());
        } catch (RuntimeException | LinkageError e) {
            getLogger().log(Level.SEVERE, "Native view only in " + world.getName(), e);
        }
    }

    boolean enabledDimension(ResourceKey<?> dimension) {
        for (var source : worlds.values()) if (source.level.dimension().equals(dimension)) return true;
        return false;
    }

    @EventHandler public void onWorldLoad(WorldLoadEvent event) { open(event.getWorld()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        var source = worlds.remove(event.getWorld());
        if (source != null) source.close();
    }

    private Predicate<UUID> detector(String name, String instance, String method) {
        try {
            var type = Class.forName(name);
            var api = type.getMethod(instance).invoke(null);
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

    private void attach(Channel channel) {
        if (stopped || !channel.isActive() || channel.pipeline().get(NativeBridge.NAME) != null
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
        if (bedrock.test(player.getUniqueId())) {
            channel.eventLoop().execute(() -> {
                var bridge = bridges.remove(channel);
                if (bridge != null) bridge.detach();
            });
            return;
        }
        channel.eventLoop().execute(() -> {
            attach(channel);
            var bridge = bridges.get(channel);
            if (bridge != null) bridge.joined();
        });
        player.getScheduler().runAtFixedRate(this, new java.util.function.Consumer<ScheduledTask>() {
            int distance, ticks;
            final Location location = new Location(null, 0, 0, 0);
            @Override public void accept(ScheduledTask task) {
                if (!channel.isActive()) { task.cancel(); return; }
                if (ticks++ % 20 == 0) distance = permitted(player);
                player.getLocation(location);
                var source = worlds.get(location.getWorld());
                int x = location.getBlockX() >> 4, z = location.getBlockZ() >> 4;
                int target = Math.min(distance, Math.max(2, player.getClientViewDistance()));
                int vanilla = Math.max(2, player.getSendViewDistance());
                channel.eventLoop().execute(() -> {
                    var bridge = bridges.get(channel);
                    if (!stopped && bridge != null) bridge.tick(source, x, z, target, vanilla);
                });
            }
        }, null, 1, 1);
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
        var source = worlds.get(chunk.getWorld());
        if (source == null) return;
        int x = chunk.getX(), z = chunk.getZ();
        var loaded = source.level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
        source.changed(x, z, true, loaded == null || !SkyChunkEncoder.allAir(loaded));
    }

    private void dirty(Block block) {
        var source = worlds.get(block.getWorld());
        if (source != null) source.changed(block.getX() >> 4, block.getZ() >> 4, false, true);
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
}
