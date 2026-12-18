package dev.skyhorizons.platform;

import dev.skyhorizons.chunk.WorldChunkService;
import dev.skyhorizons.core.ChunkKeys;
import io.papermc.paper.event.connection.configuration.PlayerConnectionInitialConfigureEvent;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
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
import java.util.function.ToIntFunction;

/**
 * Bukkit/Paper event adapter with smart zero-duplicate block invalidation routing:
 * single-block player edits skip redundant Bukkit invalidations when covered by Netty delta streaming,
 * while Bedrock/non-session edits, Anti-Xray worlds, sign edits, explosions, and tree growth always invalidate cleanly.
 */
public final class PlatformListeners implements Listener {
    @FunctionalInterface
    interface ChunkCoordConsumer {
        void accept(int cx, int cz);
    }

    private final SkyHorizonsPlugin plugin;

    public PlatformListeners(SkyHorizonsPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginEnable(PluginEnableEvent event) {
        if ("LuckPerms".equals(event.getPlugin().getName())) plugin.onLuckPermsStateChanged(true);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPluginDisable(PluginDisableEvent event) {
        if ("LuckPerms".equals(event.getPlugin().getName())) plugin.onLuckPermsStateChanged(false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        plugin.worlds().open(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldUnload(WorldUnloadEvent event) {
        plugin.worlds().close(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!event.isNewChunk()) return;
        WorldChunkService svc = plugin.worlds().get(event.getWorld());
        if (svc != null) {
            var c = event.getChunk();
            svc.enqueueChanged(c.getX(), c.getZ(), true, true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerConfigure(PlayerConnectionInitialConfigureEvent event) {
        plugin.onPlayerConfigure(event);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        plugin.onPlayerJoin(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        plugin.onPlayerQuit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChangedWorld(PlayerChangedWorldEvent event) {
        plugin.onPlayerChangedWorld(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() == event.getTo().getWorld()) return;
        plugin.onCrossWorldTeleport(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onHideEntity(PlayerHideEntityEvent event) {
        if (event.getEntity() instanceof Player hidden) {
            plugin.setFarPlayerHidden(event.getPlayer(), hidden.getUniqueId(), true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onShowEntity(PlayerShowEntityEvent event) {
        if (event.getEntity() instanceof Player shown) {
            plugin.setFarPlayerHidden(event.getPlayer(), shown.getUniqueId(), false);
        }
    }

    private void dirtySingle(Block block) {
        WorldChunkService svc = plugin.worlds().get(block.getWorld());
        if (svc != null) svc.enqueueChanged(block.getX() >> 4, block.getZ() >> 4, false, true);
    }

    private void dirtySingleIfUncovered(Player actor, Block block) {
        WorldChunkService svc = plugin.worlds().get(block.getWorld());
        if (svc == null) return;
        if (svc.isDeltaEnabled() && actor != null && plugin.hasActiveSession(actor)) return;
        svc.enqueueChanged(block.getX() >> 4, block.getZ() >> 4, false, true);
    }

    static <T> void forEachUniqueChunk(
        List<T> items,
        ToIntFunction<T> blockX,
        ToIntFunction<T> blockZ,
        ChunkCoordConsumer consumer
    ) {
        int size = items.size();
        if (size == 0) return;
        T first = items.get(0);
        int firstCx = blockX.applyAsInt(first) >> 4, firstCz = blockZ.applyAsInt(first) >> 4;
        consumer.accept(firstCx, firstCz);
        if (size == 1) return;
        long firstKey = ChunkKeys.pack(firstCx, firstCz);
        LongOpenHashSet seen = null;
        for (int i = 1; i < size; i++) {
            T item = items.get(i);
            int cx = blockX.applyAsInt(item) >> 4, cz = blockZ.applyAsInt(item) >> 4;
            long key = ChunkKeys.pack(cx, cz);
            if (key == firstKey) continue;
            if (seen == null) seen = new LongOpenHashSet(4);
            if (seen.add(key)) consumer.accept(cx, cz);
        }
    }

    private void dirtyStates(World world, List<BlockState> states) {
        WorldChunkService svc = plugin.worlds().get(world);
        if (svc != null) {
            forEachUniqueChunk(states, BlockState::getX, BlockState::getZ, (cx, cz) -> svc.enqueueChanged(cx, cz, false, true));
        }
    }

    private void invalidateBlocks(World world, List<Block> blocks) {
        WorldChunkService svc = plugin.worlds().get(world);
        if (svc != null) {
            forEachUniqueChunk(blocks, Block::getX, Block::getZ, svc::enqueueInvalidate);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multi) {
            WorldChunkService svc = plugin.worlds().get(event.getBlock().getWorld());
            if (svc != null && !(svc.isDeltaEnabled() && plugin.hasActiveSession(event.getPlayer()))) {
                dirtyStates(event.getBlock().getWorld(), multi.getReplacedBlockStates());
            }
        } else {
            dirtySingleIfUncovered(event.getPlayer(), event.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        dirtySingleIfUncovered(event.getPlayer(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        dirtySingle(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        dirtySingleIfUncovered(event.getPlayer(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        dirtySingleIfUncovered(event.getPlayer(), event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onStructureGrow(StructureGrowEvent event) {
        dirtyStates(event.getWorld(), event.getBlocks());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        invalidateBlocks(event.getBlock().getWorld(), event.blockList());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        invalidateBlocks(event.getLocation().getWorld(), event.blockList());
    }
}
