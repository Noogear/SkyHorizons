package dev.skyhorizons.command;

import dev.skyhorizons.SkyHorizons;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

// Structured Adventure & plain-text diagnostics formatter for /sh stats.
public final class StatsFormatter {
    static final int MAX_PLAYERS_SHOWN = 10;

    public record WorldSummary(List<String> active, List<String> disabled) {}

    public record GlobalSnapshot(
        long uptimeSeconds,
        String transportMode,
        int distance,
        long playerRateBytes,
        long globalRateBytes,
        boolean luckPerms,
        WorldSummary worlds,
        long cacheUsedBytes,
        long cacheLimitBytes,
        int cacheEntries,
        long cacheHits,
        long cacheMisses,
        int inFlight,
        int maxSlots,
        long realSends,
        long airSends,
        long directSends,
        long fallbackSends,
        long wireBytes,
        long dedupedInvalidates,
        long suppressedPromotions,
        int activePlayers,
        int totalQueued,
        int congestedPlayers,
        boolean farPlayersEnabled,
        int farPlayerTargets,
        int farPlayerReplicas
    ) {}

    public record PlayerSnapshot(
        String name,
        String world,
        int horizon,
        int nativeRadius,
        int clientRadius,
        int sent,
        int queue,
        int refresh,
        int farReplicas,
        String pathMode,
        int windowBytes,
        int inflightBytes,
        long minRttMs,
        boolean fallback,
        boolean writable
    ) {}

    private StatsFormatter() {}

    public static List<Component> formatOverview(GlobalSnapshot s) {
        double hitRate = (s.cacheHits + s.cacheMisses) == 0 ? 0.0
            : (s.cacheHits * 100.0) / (s.cacheHits + s.cacheMisses);
        long totalDirectCheck = s.directSends + s.fallbackSends;
        double directRate = totalDirectCheck == 0 ? 0.0 : (s.directSends * 100.0) / totalDirectCheck;
        double avgRateBytes = s.uptimeSeconds > 0 ? (double) s.wireBytes / s.uptimeSeconds : 0.0;

        List<Component> lines = new ArrayList<>(6);
        lines.add(Component.text("=== SkyHorizons ", NamedTextColor.GOLD, TextDecoration.BOLD)
            .append(Component.text("(uptime " + formatUptime(s.uptimeSeconds) + ") ===", NamedTextColor.GRAY)));

        lines.add(label("Mode: ")
            .append(Component.text(s.transportMode, NamedTextColor.AQUA))
            .append(sep()).append(Component.text("distance=" + s.distance + " (cylindrical)", NamedTextColor.WHITE))
            .append(sep()).append(Component.text(
                String.format(Locale.ROOT, "rate=%d/%d MiB/s", s.playerRateBytes >>> 20, s.globalRateBytes >>> 20),
                NamedTextColor.WHITE))
            .append(sep()).append(Component.text("perms=" + (s.luckPerms ? "LuckPerms" : "polling(5s)"), NamedTextColor.GRAY)));

        String activeList = s.worlds.active.isEmpty() ? "none" : String.join(", ", s.worlds.active);
        Component worldsLine = label("Worlds: ")
            .append(Component.text(s.worlds.active.size() + " active ", NamedTextColor.GREEN))
            .append(Component.text("[" + activeList + "]", NamedTextColor.WHITE));
        if (!s.worlds.disabled.isEmpty()) {
            worldsLine = worldsLine.append(sep())
                .append(Component.text(s.worlds.disabled.size() + " disabled ", NamedTextColor.YELLOW))
                .append(Component.text("[" + String.join(", ", s.worlds.disabled) + "]", NamedTextColor.GRAY));
        }
        lines.add(worldsLine);

        lines.add(label("Cache: ")
            .append(Component.text(String.format(Locale.ROOT, "%.1f / %.0f MiB",
                s.cacheUsedBytes / 1_048_576.0, s.cacheLimitBytes / 1_048_576.0), NamedTextColor.WHITE))
            .append(Component.text(String.format(Locale.ROOT, " (%d entries, %.1f%% hit)", s.cacheEntries, hitRate),
                NamedTextColor.GRAY))
            .append(sep())
            .append(Component.text("inFlight=" + s.inFlight + "/" + s.maxSlots,
                s.inFlight >= s.maxSlots ? NamedTextColor.RED : NamedTextColor.WHITE)));

        lines.add(label("Traffic: ")
            .append(Component.text(s.realSends + " real, " + s.airSends + " air", NamedTextColor.WHITE))
            .append(Component.text(String.format(Locale.ROOT, " (%.1f%% direct)", directRate), NamedTextColor.GREEN))
            .append(sep())
            .append(Component.text(formatBytes(s.wireBytes) + " wire (" + formatBytes((long) avgRateBytes) + "/s)",
                NamedTextColor.AQUA))
            .append(sep())
            .append(Component.text("dedup=" + s.dedupedInvalidates + " suppressed=" + s.suppressedPromotions,
                NamedTextColor.GRAY)));

        Component playersLine = label("Players: ")
            .append(Component.text(s.activePlayers + " active", NamedTextColor.WHITE))
            .append(sep()).append(Component.text("queued=" + s.totalQueued, NamedTextColor.WHITE))
            .append(sep()).append(Component.text("congested(fallback)=" + s.congestedPlayers,
                s.congestedPlayers > 0 ? NamedTextColor.RED : NamedTextColor.GREEN))
            .append(sep()).append(Component.text(
                s.farPlayersEnabled
                    ? "farPlayers=" + s.farPlayerReplicas + " replicas (" + s.farPlayerTargets + " indexed)"
                    : "farPlayers=off",
                s.farPlayersEnabled ? NamedTextColor.AQUA : NamedTextColor.GRAY));
        lines.add(playersLine);

        return lines;
    }

    public static List<Component> formatPlayers(List<PlayerSnapshot> players) {
        if (players.isEmpty()) {
            return List.of(Component.text("SkyHorizons: no active horizon players online.", NamedTextColor.GRAY));
        }
        List<PlayerSnapshot> sorted = new ArrayList<>(players);
        sorted.sort(Comparator.comparing(PlayerSnapshot::fallback).reversed()
            .thenComparingInt(PlayerSnapshot::queue).reversed()
            .thenComparingInt(PlayerSnapshot::sent).reversed()
            .thenComparing(PlayerSnapshot::name));

        int shown = Math.min(MAX_PLAYERS_SHOWN, sorted.size());
        List<Component> lines = new ArrayList<>(shown + 2);
        lines.add(Component.text("=== SkyHorizons Players (" + shown + "/" + sorted.size() + ") ===",
            NamedTextColor.GOLD, TextDecoration.BOLD));
        for (int i = 0; i < shown; i++) {
            lines.add(formatPlayerLine(sorted.get(i)));
        }
        if (sorted.size() > shown) {
            lines.add(Component.text("... and " + (sorted.size() - shown)
                + " more (use /sh stats <player> for details)", NamedTextColor.GRAY));
        }
        return lines;
    }

    static Component formatPlayerLine(PlayerSnapshot p) {
        String rtt = p.minRttMs < 0 ? "n/a" : p.minRttMs + "ms";
        NamedTextColor linkColor = p.fallback ? NamedTextColor.RED : NamedTextColor.GREEN;
        return Component.text(p.name, NamedTextColor.YELLOW)
            .append(Component.text(" [" + p.world + "]: ", NamedTextColor.GRAY))
            .append(Component.text("view=" + p.horizon + "/" + p.nativeRadius + " (client=" + p.clientRadius + ")",
                NamedTextColor.WHITE))
            .append(sep())
            .append(Component.text("sent=" + p.sent + ", queue=" + p.queue + ", refresh=" + p.refresh
                + ", far=" + p.farReplicas,
                NamedTextColor.WHITE))
            .append(sep())
            .append(Component.text("path=" + p.pathMode, NamedTextColor.AQUA))
            .append(sep())
            .append(Component.text("link=" + formatBytes(p.windowBytes) + " win, "
                + formatBytes(p.inflightBytes) + " inflight, minRTT=" + rtt
                + (p.fallback ? " [FALLBACK]" : ""), linkColor))
            .append(sep())
            .append(Component.text("writable=" + p.writable,
                p.writable ? NamedTextColor.GRAY : NamedTextColor.RED));
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1_048_576) return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        if (bytes < 1_073_741_824L) return String.format(Locale.ROOT, "%.1f MiB", bytes / 1_048_576.0);
        return String.format(Locale.ROOT, "%.2f GiB", bytes / 1_073_741_824.0);
    }

    public static String formatUptime(long seconds) {
        if (seconds < 0) seconds = 0;
        long d = seconds / 86400;
        long h = (seconds % 86400) / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        if (d > 0) return String.format(Locale.ROOT, "%dd %dh %dm", d, h, m);
        if (h > 0) return String.format(Locale.ROOT, "%dh %dm %ds", h, m, s);
        if (m > 0) return String.format(Locale.ROOT, "%dm %ds", m, s);
        return s + "s";
    }

    private static Component label(String text) {
        return Component.text(text, NamedTextColor.GRAY);
    }

    private static Component sep() {
        return Component.text(" | ", NamedTextColor.DARK_GRAY);
    }
}
