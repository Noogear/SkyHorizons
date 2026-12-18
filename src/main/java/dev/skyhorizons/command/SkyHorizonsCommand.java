package dev.skyhorizons.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.skyhorizons.SkyHorizons;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class SkyHorizonsCommand {
    private final SkyHorizons plugin;

    public SkyHorizonsCommand(SkyHorizons plugin) {
        this.plugin = plugin;
    }

    public void register() {
        var pm = Bukkit.getPluginManager();
        if (pm.getPermission("skyhorizons.admin") == null) {
            pm.addPermission(new Permission("skyhorizons.admin",
                "Access /skyhorizons stats, reload, and refresh", PermissionDefault.OP));
        }
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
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
                    plugin.reloadFromCommand(ctx.getSource().getSender());
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("refresh").executes(ctx -> {
                    plugin.refreshFromCommand(ctx.getSource().getSender());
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
            var src = plugin.worldSource(((CraftWorld) w).getHandle());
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
            var bridge = plugin.bridgeOf(p);
            if (bridge != null) list.add(bridge.snapshot(p.getName()));
        }
        return list;
    }

    private void sendStats(CommandSender sender) {
        var c = plugin.cache;
        var cfg = plugin.settings;
        boolean raw = plugin.isRawMode();
        var players = collectPlayerSnapshots();
        int totalQueued = 0, congested = 0, totalReplicas = 0;
        for (var ps : players) {
            totalQueued += ps.queue();
            totalReplicas += ps.farReplicas();
            if (ps.fallback()) congested++;
        }
        var snap = new StatsFormatter.GlobalSnapshot(
            plugin.uptimeSeconds(),
            plugin.transportMode(),
            cfg.distance(),
            cfg.effectivePlayerRate(raw),
            cfg.effectiveGlobalRate(raw),
            plugin.isPermissionEventDriven(),
            collectWorlds(),
            c.usedBytes(),
            c.limitBytes(),
            c.size(),
            c.hits(),
            c.misses(),
            256 - plugin.slots.availablePermits(),
            256,
            plugin.realSends.sum(),
            plugin.airSends.sum(),
            plugin.directSends.sum(),
            plugin.fallbackSends.sum(),
            plugin.wireBytes.sum(),
            plugin.dedupedInvalidates.sum(),
            plugin.suppressedPromotions.sum(),
            players.size(),
            totalQueued,
            congested,
            cfg.farPlayers().enabled(),
            plugin.farPlayers.size(),
            totalReplicas
        );
        for (Component line : StatsFormatter.formatOverview(snap)) sender.sendMessage(line);
        if (cfg.unloadedChunks().mode().synthesizes()) {
            sender.sendMessage(Component.text("Unloaded: ", NamedTextColor.GRAY)
                .append(Component.text("mode=" + cfg.unloadedChunks().mode().name().toLowerCase(java.util.Locale.ROOT), NamedTextColor.AQUA))
                .append(Component.text(" | synth=" + plugin.synthGenerated.sum() + " structures=" + cfg.unloadedChunks().structures() + " trees=" + cfg.unloadedChunks().trees(), NamedTextColor.WHITE)));
        }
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
        var ch = SkyHorizons.channelOf(target);
        var bridge = plugin.bridgeOf(ch);
        if (bridge == null) {
            String reason = plugin.isBedrock(target.getUniqueId()) ? "Bedrock player skipped"
                : SkyHorizons.isFakeChannel(ch) ? "fake/embedded channel skipped" : "not attached";
            sender.sendMessage(Component.text("SkyHorizons: " + target.getName()
                + " has no active horizon session (" + reason + ").", NamedTextColor.YELLOW));
            return;
        }
        sender.sendMessage(StatsFormatter.formatPlayerLine(bridge.snapshot(target.getName())));
    }
}
