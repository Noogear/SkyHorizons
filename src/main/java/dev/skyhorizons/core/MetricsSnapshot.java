package dev.skyhorizons.core;

import java.util.List;

/** Immutable metric snapshot records shared between stream/chunk services and command presenters. */
public final class MetricsSnapshot {
    private MetricsSnapshot() {}

    public record WorldSummary(List<String> active, List<String> disabled) {}

    public record GlobalSnapshot(
        long uptimeSeconds,
        String transportMode,
        int distance,
        long playerRateBytes,
        long globalRateBytes,
        int realPerTick,
        int airPerTick,
        int liveCapturesPerTick,
        int workers,
        int inFlightSlots,
        int maxSlots,
        long cacheUsedBytes,
        long cacheLimitBytes,
        int cacheEntries,
        long cacheHits,
        long cacheMisses,
        long realSends,
        long airSends,
        long directSends,
        long fallbackSends,
        long wireBytes,
        long dedupedInvalidates,
        long suppressedPromotions,
        long synthGenerated,
        int activePlayers,
        int totalPlayers,
        int totalQueued,
        int congestedPlayers,
        boolean bedrockSkip,
        boolean farPlayersEnabled,
        int farPlayersIndexed,
        int farPlayersActiveReplicas,
        boolean permissionEventDriven,
        boolean stripLogic,
        boolean stripFar,
        int deltaIntervalTicks,
        int deltaMaxBlocks,
        List<String> activeWorlds,
        List<String> disabledWorlds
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
        int windowBytes,
        int outstandingBytes,
        long minRttMillis,
        boolean fallback,
        String pathMode,
        int farReplicas,
        boolean writable
    ) {}
}
