package dev.skyhorizons.platform;

import dev.skyhorizons.core.MetricsSnapshot;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure presentation layer formatting {@link MetricsSnapshot} records into Adventure {@link Component} output.
 * Uses {@link Component#append} and {@link Component#join} (avoiding {@code TextComponent.Builder#build})
 * for binary compatibility across Adventure 4 and Adventure 5 runtimes.
 */
public final class StatsPresenter {
    static final int MAX_PLAYERS_SHOWN = 10;

    private static final TextColor ACCENT = TextColor.color(0x55CCFF);
    private static final TextColor MUTED = NamedTextColor.GRAY;
    private static final TextColor VALUE = NamedTextColor.WHITE;
    private static final TextColor GOOD = NamedTextColor.GREEN;
    private static final TextColor WARN = NamedTextColor.YELLOW;

    private StatsPresenter() {}

    public static Component formatGlobal(MetricsSnapshot.GlobalSnapshot s) {
        long totalLookups = s.cacheHits() + s.cacheMisses();
        String hitRate = totalLookups == 0 ? "0.0%" : String.format(Locale.ROOT, "%.1f%%", (s.cacheHits() * 100.0) / totalLookups);
        long totalSends = s.directSends() + s.fallbackSends();
        String directPct = totalSends == 0 ? "0.0%" : String.format(Locale.ROOT, "%.1f%%", (s.directSends() * 100.0) / totalSends);
        double wireMb = s.wireBytes() / (1024.0 * 1024.0);
        double avgRateKbs = s.uptimeSeconds() > 0 ? (s.wireBytes() / 1024.0) / s.uptimeSeconds() : 0.0;

        List<Component> lines = List.of(
            Component.text("SkyHorizons ", ACCENT)
                .append(Component.text("v2 ", MUTED))
                .append(Component.text("(uptime " + formatDuration(s.uptimeSeconds()) + ", " + s.transportMode() + ")", MUTED)),
            kv("Distance", s.distance() + " chunks")
                .append(sep())
                .append(kv("Rate", formatRate(s.playerRateBytes()) + "/player, " + formatRate(s.globalRateBytes()) + " global")),
            kv("Players", s.activePlayers() + "/" + s.totalPlayers()
                + " (queued " + s.totalQueued() + ", congested " + s.congestedPlayers() + ")"),
            kv("Cache", formatBytes(s.cacheUsedBytes()) + "/" + formatBytes(s.cacheLimitBytes())
                + " (" + s.cacheEntries() + " entries, hit " + hitRate + ")"),
            kv("Sends", "real=" + s.realSends() + " air=" + s.airSends()
                + " synth=" + s.synthGenerated()
                + " direct=" + directPct
                + String.format(Locale.ROOT, " wire=%.2f MiB (%.1f KiB/s)", wireMb, avgRateKbs)),
            kv("Pipeline", "workers=" + s.workers()
                + " slots=" + s.inFlightSlots() + "/" + s.maxSlots()
                + " dedup=" + s.dedupedInvalidates()
                + " promoSkip=" + s.suppressedPromotions()),
            kv("Features",
                "farPlayers=" + (s.farPlayersEnabled() ? ("on(" + s.farPlayersIndexed() + "/" + s.farPlayersActiveReplicas() + ")") : "off")
                + " delta=" + (s.deltaIntervalTicks() > 0 ? (s.deltaIntervalTicks() + "t/" + s.deltaMaxBlocks()) : "off")
                + " strip=" + (s.stripLogic() ? "logic" : "-") + "/" + (s.stripFar() ? "far" : "-")
                + " perms=" + (s.permissionEventDriven() ? "event" : "poll")
                + " bedrockSkip=" + s.bedrockSkip()),
            kv("Worlds", "active=[" + String.join(", ", s.activeWorlds()) + "]"
                + (s.disabledWorlds().isEmpty() ? "" : " disabled=[" + String.join(", ", s.disabledWorlds()) + "]"))
        );
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    public static Component formatPlayer(MetricsSnapshot.PlayerSnapshot p) {
        Component thirdLine = kv("path", p.pathMode())
            .append(sep())
            .append(kv("farReplicas", String.valueOf(p.farReplicas())));
        if (!p.writable()) {
            thirdLine = thirdLine.append(sep()).append(Component.text("writable=false", WARN));
        }
        List<Component> lines = List.of(
            Component.text("Horizon [", ACCENT)
                .append(Component.text(p.name(), VALUE))
                .append(Component.text("] ", ACCENT))
                .append(kv("world", p.world()))
                .append(sep())
                .append(kv("radius", p.horizon() + " (native=" + p.nativeRadius() + ", client=" + p.clientRadius() + ")")),
            kv("chunks", "sent=" + p.sent() + " queue=" + p.queue() + " refresh=" + p.refresh())
                .append(sep())
                .append(kv("link", "win=" + formatBytes(p.windowBytes())
                    + " out=" + formatBytes(p.outstandingBytes())
                    + " rtt=" + (p.minRttMillis() < 0 ? "n/a" : p.minRttMillis() + "ms")
                    + (p.fallback() ? " FALLBACK" : ""))),
            thirdLine
        );
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    public static Component formatPlayerList(List<MetricsSnapshot.PlayerSnapshot> list) {
        if (list.isEmpty()) {
            return Component.text("No active horizon sessions.", MUTED);
        }
        List<MetricsSnapshot.PlayerSnapshot> sorted = new ArrayList<>(list);
        sorted.sort(Comparator.comparing(MetricsSnapshot.PlayerSnapshot::fallback, Comparator.reverseOrder())
            .thenComparing(Comparator.comparingInt(MetricsSnapshot.PlayerSnapshot::queue).reversed())
            .thenComparing(Comparator.comparingInt(MetricsSnapshot.PlayerSnapshot::sent).reversed())
            .thenComparing(MetricsSnapshot.PlayerSnapshot::name));

        int shown = Math.min(MAX_PLAYERS_SHOWN, sorted.size());
        List<Component> lines = new ArrayList<>(shown + 2);
        lines.add(Component.text("Active Horizon Sessions (" + shown + "/" + sorted.size() + "):", ACCENT));
        for (int i = 0; i < shown; i++) {
            var p = sorted.get(i);
            lines.add(Component.text(" - " + p.name(), VALUE)
                .append(Component.text(" [" + p.world() + "] r=" + p.horizon() + "/" + p.nativeRadius()
                    + " sent=" + p.sent() + " q=" + p.queue()
                    + " path=" + p.pathMode()
                    + (p.fallback() ? " (fallback)" : "")
                    + (!p.writable() ? " [writable=false]" : ""),
                    (p.fallback() || !p.writable()) ? WARN : GOOD)));
        }
        if (sorted.size() > shown) {
            lines.add(Component.text("... and " + (sorted.size() - shown)
                + " more (use /sh stats <player> for details)", MUTED));
        }
        return Component.join(JoinConfiguration.newlines(), lines);
    }

    private static Component kv(String key, String val) {
        return Component.text(key + ": ", MUTED).append(Component.text(val, VALUE));
    }

    private static Component sep() {
        return Component.text(" | ", MUTED);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.1fKiB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.ROOT, "%.2fMiB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2fGiB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    public static String formatRate(long bytesPerSec) {
        return formatBytes(bytesPerSec) + "/s";
    }

    public static String formatDuration(long sec) {
        if (sec < 0) sec = 0;
        long d = sec / 86400;
        long h = (sec % 86400) / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (d > 0) return d + "d" + h + "h" + m + "m";
        if (h > 0) return h + "h" + m + "m" + s + "s";
        if (m > 0) return m + "m" + s + "s";
        return s + "s";
    }
}
