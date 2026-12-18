package dev.skyhorizons.platform;

import dev.skyhorizons.chunk.WorldChunkService;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;

/**
 * Thin Bukkit/Paper event adapter delegating world, chunk, and player lifecycle events to {@link SkyHorizonsPlugin}.
 */
public final class PlatformListeners implements Listener {
    private final SkyHorizonsPlugin plugin;

    public PlatformListeners(SkyHorizonsPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldLoad(WorldLoadEvent event) {
        plugin.worlds().open(event.getWorld());
    }

    @EventHandler(priority = EventPriority.MONITOR)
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
    public void onChunkUnload(ChunkUnloadEvent event) {
        WorldChunkService svc = plugin.worlds().get(event.getWorld());
        if (svc != null) {
            var c = event.getChunk();
            svc.enqueueChanged(c.getX(), c.getZ(), false, true);
        }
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
}
