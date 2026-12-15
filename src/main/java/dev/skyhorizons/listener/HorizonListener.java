package dev.skyhorizons.listener;

import dev.skyhorizons.SkyHorizons;
import dev.skyhorizons.nms.PacketAccess;
import dev.skyhorizons.stream.HorizonPacer;
import io.papermc.paper.connection.PaperCommonConnection;
import io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerHideEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerShowEntityEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.List;
import java.util.UUID;

public final class HorizonListener implements Listener {
    private final SkyHorizons plugin;

    public HorizonListener(SkyHorizons plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals("LuckPerms")) {
            plugin.onLuckPermsStateChanged(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals("LuckPerms")) {
            plugin.onLuckPermsStateChanged(false);
        }
    }

    @EventHandler
    public void onWorldLoad(WorldLoadEvent event) {
        plugin.openWorld(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        plugin.closeWorld(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        plugin.farPlayers.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (!(event.getEntity() instanceof Player hidden)) return;
        var bridge = plugin.bridgeOf(event.getPlayer());
        if (bridge != null) bridge.farPlayers.setHidden(hidden.getUniqueId(), true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (!(event.getEntity() instanceof Player shown)) return;
        var bridge = plugin.bridgeOf(event.getPlayer());
        if (bridge != null) bridge.farPlayers.setHidden(shown.getUniqueId(), false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void configure(PlayerConnectionInitialConfigureEvent event) {
        var connection = event.getConnection();
        UUID id = connection.getProfile().getId();
        if ((id != null && plugin.isBedrock(id)) || !(connection instanceof PaperCommonConnection<?> paper)) return;
        try {
            var channel = PacketAccess.channel(paper);
            channel.eventLoop().execute(() -> plugin.attachChannel(channel));
        } catch (ReflectiveOperationException | LinkageError e) {
            plugin.getLogger().warning("Attaching after login: " + e);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        plugin.startPlayer(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void changedWorld(PlayerChangedWorldEvent event) {
        plugin.onPlayerChangedWorld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() == event.getTo().getWorld()) return;
        var channel = SkyHorizons.channelOf(event.getPlayer());
        if (channel == null) return;
        channel.eventLoop().execute(() -> {
            var bridge = plugin.bridgeOf(channel);
            if (bridge != null) bridge.teleport();
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void load(ChunkLoadEvent event) {
        if (!event.isNewChunk()) return;
        var chunk = event.getChunk();
        var source = plugin.worldSource(((CraftWorld) chunk.getWorld()).getHandle());
        if (source != null) source.enqueueChanged(chunk.getX(), chunk.getZ(), true, true);
    }

    private void dirty(Block block) {
        var source = plugin.worldSource(((CraftWorld) block.getWorld()).getHandle());
        if (source != null) source.enqueueChanged(block.getX() >> 4, block.getZ() >> 4, false, true);
    }

    private void invalidateBlocks(World world, List<Block> blocks) {
        var source = plugin.worldSource(((CraftWorld) world).getHandle());
        if (source == null || blocks.isEmpty()) return;
        int size = blocks.size();
        Block first = blocks.get(0);
        int firstCx = first.getX() >> 4, firstCz = first.getZ() >> 4;
        source.enqueueInvalidate(firstCx, firstCz);
        if (size == 1) return;
        long firstKey = HorizonPacer.key(firstCx, firstCz);
        LongOpenHashSet seen = null;
        for (int i = 1; i < size; i++) {
            Block block = blocks.get(i);
            int cx = block.getX() >> 4, cz = block.getZ() >> 4;
            long key = HorizonPacer.key(cx, cz);
            if (key == firstKey) continue;
            if (seen == null) seen = new LongOpenHashSet(4);
            if (seen.add(key)) source.enqueueInvalidate(cx, cz);
        }
    }

    private void dirtyStates(World world, List<org.bukkit.block.BlockState> states) {
        var source = plugin.worldSource(((CraftWorld) world).getHandle());
        if (source == null || states.isEmpty()) return;
        int size = states.size();
        if (size == 1) {
            var s = states.get(0);
            source.enqueueChanged(s.getX() >> 4, s.getZ() >> 4, false, true);
            return;
        }
        long firstKey = HorizonPacer.key(states.get(0).getX() >> 4, states.get(0).getZ() >> 4);
        source.enqueueChanged((int) firstKey, (int) (firstKey >> 32), false, true);
        LongOpenHashSet seen = null;
        for (int i = 1; i < size; i++) {
            var s = states.get(i);
            int cx = s.getX() >> 4, cz = s.getZ() >> 4;
            long key = HorizonPacer.key(cx, cz);
            if (key == firstKey) continue;
            if (seen == null) seen = new LongOpenHashSet(4);
            if (seen.add(key)) source.enqueueChanged(cx, cz, false, true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) dirtyStates(event.getBlock().getWorld(), multi.getReplacedBlockStates());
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
    public void grow(StructureGrowEvent event) { dirtyStates(event.getWorld(), event.getBlocks()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void blockExplode(BlockExplodeEvent event) { invalidateBlocks(event.getBlock().getWorld(), event.blockList()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void entityExplode(EntityExplodeEvent event) { invalidateBlocks(event.getLocation().getWorld(), event.blockList()); }
}
