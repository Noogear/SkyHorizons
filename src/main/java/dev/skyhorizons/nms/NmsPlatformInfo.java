package dev.skyhorizons.nms;

import ca.spottedleaf.moonrise.common.PlatformHooks;
import io.netty.channel.Channel;
import io.papermc.paper.configuration.GlobalConfiguration;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.spigotmc.SpigotConfig;

import java.util.zip.Deflater;

/**
 * Isolates Paper/Spigot/CraftBukkit runtime introspection (compression, proxies, channels, tracking range).
 */
public final class NmsPlatformInfo {
    private NmsPlatformInfo() {}

    public static int paperCompressionLevel() {
        try {
            var global = GlobalConfiguration.get();
            if (global != null && global.misc != null && global.misc.compressionLevel != null) {
                int level = global.misc.compressionLevel.value().orElse(Deflater.DEFAULT_COMPRESSION);
                if (level >= -1 && level <= 9) return level;
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return Deflater.DEFAULT_COMPRESSION;
    }

    public static boolean isVelocityProxy() {
        try {
            var global = GlobalConfiguration.get();
            return global != null && global.proxies != null && global.proxies.velocity != null
                && global.proxies.velocity.enabled;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static boolean isBungeeProxy() {
        try {
            return SpigotConfig.bungee;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static String proxyLabel() {
        if (isVelocityProxy()) return "velocity";
        if (isBungeeProxy()) return "bungee";
        return "";
    }

    public static int compressionThreshold() {
        try {
            MinecraftServer server = ((CraftServer) Bukkit.getServer()).getServer();
            return server.getCompressionThreshold();
        } catch (RuntimeException | LinkageError ignored) {
            return 256;
        }
    }

    public static ServerPlayer handleOf(Player player) {
        return player instanceof CraftPlayer cp ? cp.getHandle() : null;
    }

    public static Channel channelOf(Player player) {
        ServerPlayer handle = handleOf(player);
        return handle != null ? handle.connection.connection.channel : null;
    }

    public static boolean isFakeChannel(Channel channel) {
        if (channel == null) return true;
        if (!channel.isRegistered() || !channel.isActive()) return true;
        return channel.remoteAddress() == null;
    }

    public static ServerLevel levelOf(World world) {
        return world instanceof CraftWorld cw ? cw.getHandle() : null;
    }

    public static int playerTrackingRange(ServerLevel level) {
        try {
            return level.spigotConfig.playerTrackingRange;
        } catch (RuntimeException | LinkageError ignored) {
            return 48;
        }
    }

    public static int sendViewDistance(ServerPlayer player) {
        try {
            int d = PlatformHooks.get().getSendViewDistance(player);
            if (d >= 2) return d;
        } catch (RuntimeException | LinkageError ignored) {}
        return Math.max(2, player.level().getServer().getPlayerList().getViewDistance());
    }
}
