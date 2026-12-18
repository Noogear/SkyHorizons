package dev.skyhorizons.platform;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * Registers the {@code /skyhorizons} (alias {@code /sh}) Brigadier admin command tree.
 */
public final class AdminCommands {
    private AdminCommands() {}

    public static void register(SkyHorizonsPlugin plugin) {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands commands = event.registrar();
            var root = Commands.literal("skyhorizons")
                .requires(src -> src.getSender().hasPermission("skyhorizons.admin"))
                .executes(ctx -> {
                    ctx.getSource().getSender().sendMessage(StatsPresenter.formatGlobal(plugin.globalSnapshot()));
                    return Command.SINGLE_SUCCESS;
                })
                .then(Commands.literal("stats")
                    .executes(ctx -> {
                        ctx.getSource().getSender().sendMessage(StatsPresenter.formatGlobal(plugin.globalSnapshot()));
                        return Command.SINGLE_SUCCESS;
                    })
                    .then(Commands.literal("players")
                        .executes(ctx -> {
                            ctx.getSource().getSender().sendMessage(StatsPresenter.formatPlayerList(plugin.playerSnapshots()));
                            return Command.SINGLE_SUCCESS;
                        }))
                    .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((ctx, builder) -> {
                            for (Player p : Bukkit.getOnlinePlayers()) builder.suggest(p.getName());
                            return builder.buildFuture();
                        })
                        .executes(ctx -> {
                            String name = StringArgumentType.getString(ctx, "player");
                            Player target = Bukkit.getPlayerExact(name);
                            CommandSender sender = ctx.getSource().getSender();
                            if (target == null) {
                                sender.sendMessage("Player not found: " + name);
                                return 0;
                            }
                            var snap = plugin.playerSnapshot(target);
                            if (snap == null) {
                                sender.sendMessage("No active horizon session for " + target.getName());
                                return 0;
                            }
                            sender.sendMessage(StatsPresenter.formatPlayer(snap));
                            return Command.SINGLE_SUCCESS;
                        })))
                .then(Commands.literal("reload")
                    .executes(ctx -> {
                        plugin.reloadFromCommand(ctx.getSource().getSender());
                        return Command.SINGLE_SUCCESS;
                    }))
                .then(Commands.literal("refresh")
                    .executes(ctx -> {
                        plugin.refreshFromCommand(ctx.getSource().getSender());
                        return Command.SINGLE_SUCCESS;
                    }))
                .build();

            commands.register(root, "SkyHorizons administration", java.util.List.of("sh"));
        });
    }
}
