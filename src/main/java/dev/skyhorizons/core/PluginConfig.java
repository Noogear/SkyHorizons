package dev.skyhorizons.core;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.Deflater;

/**
 * Pure immutable plugin configuration record.
 * Platform/NMS probing (Paper compression level, Velocity/Bungee proxy) is injected cleanly by the caller.
 */
public record PluginConfig(
    int distance,
    int workers,
    Set<String> disabled,
    Strip strip,
    int chunkCompressionLevel,
    int templateCompressionLevel,
    long maxBytes,
    long ttl,
    DirtyThrottle.Config refresh,
    int deltaIntervalTicks,
    int deltaMaxBlocks,
    FarPlayers farPlayers,
    int real,
    int air,
    int liveCaptures,
    long playerRate,
    long globalRate,
    long rawPlayerRate,
    long rawGlobalRate,
    boolean bedrockSkip,
    TerrainSynthesis terrainSynthesis
) {
    public static final int PAPER_COMPRESSION = Integer.MIN_VALUE;

    public record Strip(
        boolean logic,
        boolean far,
        Set<String> logicBlocks,
        Set<String> farBlocks,
        Set<String> noTagBlocks
    ) {
        public static final Set<String> DEFAULT_LOGIC = Set.of(
            "hopper", "barrel", "furnace", "blast_furnace", "smoker",
            "dispenser", "dropper", "crafter", "brewing_stand", "comparator",
            "jukebox", "chiseled_bookshelf", "sculk_sensor", "calibrated_sculk_sensor",
            "sculk_catalyst", "sculk_shrieker", "beehive", "bee_nest",
            "daylight_detector", "creaking_heart",
            "command_block", "jigsaw", "structure_block", "test_block", "test_instance_block"
        );
        public static final Set<String> DEFAULT_FAR = Set.of(
            "sign", "hanging_sign", "lectern", "mob_spawner", "spawner",
            "trial_spawner", "vault", "shelf", "campfire"
        );
        public static final Set<String> DEFAULT_NO_TAG = Set.of(
            "chest", "trapped_chest", "shulker_box", "ender_chest"
        );
        public static final Strip DEFAULT = new Strip(true, true, DEFAULT_LOGIC, DEFAULT_FAR, DEFAULT_NO_TAG);
    }

    public static boolean isWorldEnabled(boolean enabled, Set<String> disabledWorlds, String worldName) {
        return enabled && (disabledWorlds.isEmpty() || !disabledWorlds.contains(worldName.toLowerCase(Locale.ROOT)));
    }

    public boolean isWorldEnabled(String worldName) {
        return isWorldEnabled(true, disabled, worldName);
    }

    public record FarPlayers(boolean enabled, int maxPerViewer, int maxDistance, int slowSampleTicks, Set<String> disabledWorlds) {
        public static final FarPlayers DEFAULT = new FarPlayers(true, 16, 512, 40, Set.of());

        public boolean isEnabledIn(String worldName) {
            return isWorldEnabled(enabled, disabledWorlds, worldName);
        }
    }

    public record TerrainSynthesis(boolean enabled, int workers, boolean structures, boolean trees, Set<String> disabledWorlds) {
        public static final TerrainSynthesis DEFAULT = new TerrainSynthesis(true, 1, true, true, Set.of());

        public boolean isEnabledIn(String worldName) {
            return isWorldEnabled(enabled, disabledWorlds, worldName);
        }
    }

    private static final Map<String, Integer> DISTANCES = new HashMap<>();
    static {
        for (int i = 2; i <= 96; i++) DISTANCES.put("skyhorizons.distance." + i, i);
    }

    public static int distanceFor(String permission) {
        return DISTANCES.getOrDefault(permission, 0);
    }

    public int resolveChunkCompressionLevel(int paperDefaultLevel) {
        return chunkCompressionLevel == PAPER_COMPRESSION ? paperDefaultLevel : chunkCompressionLevel;
    }

    public long effectivePlayerRate(boolean raw) {
        return raw ? rawPlayerRate : playerRate;
    }

    public long effectiveGlobalRate(boolean raw) {
        return raw ? rawGlobalRate : globalRate;
    }

    public static PluginConfig read(FileConfiguration c) {
        return read(c, null);
    }

    public static PluginConfig read(FileConfiguration c, FileConfiguration stripConfig) {
        long playerRate = (long) number(c, "pacing.player-mib-per-second", 1, 8192) << 20;
        long globalRate = (long) number(c, "pacing.global-mib-per-second", 1, 8192) << 20;
        long rawPlayerRate = rawRate(c, "pacing.raw-player-mib-per-second", Math.max(playerRate * 8L, 32L << 20));
        long rawGlobalRate = rawRate(c, "pacing.raw-global-mib-per-second", Math.max(globalRate * 2L, 256L << 20));
        long hotRefreshNs = number(c, "refresh.hot-refresh-seconds", 0, 3600) * 1_000_000_000L;
        long coldRefreshNs = Math.min(DirtyThrottle.DEFAULT_COLD_REFRESH_NS, hotRefreshNs);
        long quietResetNs = number(c, "refresh.quiet-reset-seconds", 0, 86400) * 1_000_000_000L;
        int deltaIntervalTicks = number(c, "refresh.delta-interval-ticks", 0, 200);
        int deltaMaxBlocks = number(c, "refresh.delta-max-blocks", 1, 4096);
        var strip = new Strip(
            c.getBoolean("strip.non-rendered-containers", Strip.DEFAULT.logic()),
            c.getBoolean("strip.far-be-nbt", Strip.DEFAULT.far()),
            blockEntityList(stripConfig, "non-rendered-blocks", Strip.DEFAULT_LOGIC),
            blockEntityList(stripConfig, "far-be-blocks", Strip.DEFAULT_FAR),
            blockEntityList(stripConfig, "no-tag-blocks", Strip.DEFAULT_NO_TAG)
        );
        var farPlayers = new FarPlayers(
            c.getBoolean("far-players.enabled", FarPlayers.DEFAULT.enabled()),
            optionalNumber(c, "far-players.max-per-viewer", 1, 64, FarPlayers.DEFAULT.maxPerViewer()),
            optionalNumber(c, "far-players.max-distance", 32, 2048, FarPlayers.DEFAULT.maxDistance()),
            optionalNumber(c, "far-players.slow-sample-ticks", 1, 1200, FarPlayers.DEFAULT.slowSampleTicks()),
            worldNameSet(c, "far-players.disabled-worlds")
        );
        return new PluginConfig(
            number(c, "horizon-distance", 2, 96),
            number(c, "workers", 1, 16),
            worldNameSet(c, "disabled-worlds"),
            strip,
            compressionLevel(c, "compression.chunk-level", true, PAPER_COMPRESSION),
            compressionLevel(c, "compression.template-level", false, Deflater.BEST_COMPRESSION),
            (long) number(c, "cache.max-mib", 1, 8192) << 20,
            number(c, "cache.ttl-seconds", 1, 86400) * 1_000_000_000L,
            new DirtyThrottle.Config(coldRefreshNs, hotRefreshNs, quietResetNs),
            deltaIntervalTicks,
            deltaMaxBlocks,
            farPlayers,
            number(c, "pacing.real-chunks-per-tick", 1, 128),
            number(c, "pacing.empty-chunks-per-tick", 1, 512),
            optionalNumber(c, "pacing.live-captures-per-tick", 0, 128, 16),
            playerRate,
            globalRate,
            rawPlayerRate,
            rawGlobalRate,
            c.getBoolean("bedrock-skip"),
            readTerrainSynthesis(c)
        );
    }

    private static TerrainSynthesis readTerrainSynthesis(FileConfiguration c) {
        boolean enabled = c.getBoolean("terrain-synthesis.enabled", TerrainSynthesis.DEFAULT.enabled());
        int synthWorkers = optionalNumber(c, "terrain-synthesis.workers", 1, 8, TerrainSynthesis.DEFAULT.workers());
        boolean structures = c.getBoolean("terrain-synthesis.structures", TerrainSynthesis.DEFAULT.structures());
        boolean trees = c.getBoolean("terrain-synthesis.trees", TerrainSynthesis.DEFAULT.trees());
        return new TerrainSynthesis(enabled, synthWorkers, structures, trees, worldNameSet(c, "terrain-synthesis.disabled-worlds"));
    }

    private static Set<String> worldNameSet(FileConfiguration c, String path) {
        var list = c.getStringList(path);
        if (list.isEmpty()) return Set.of();
        Set<String> names = new HashSet<>(list.size());
        for (String raw : list) {
            if (raw != null && !raw.isBlank()) names.add(raw.trim().toLowerCase(Locale.ROOT));
        }
        return Set.copyOf(names);
    }

    private static Set<String> blockEntityList(FileConfiguration c, String key, Set<String> fallback) {
        if (c == null || !c.contains(key)) return fallback;
        Set<String> ids = new HashSet<>();
        for (String raw : c.getStringList(key)) {
            if (raw == null) continue;
            String id = raw.trim().toLowerCase(Locale.ROOT);
            if (id.startsWith("minecraft:")) id = id.substring("minecraft:".length());
            if (!id.isEmpty()) ids.add(id);
        }
        return Set.copyOf(ids);
    }

    private static long rawRate(FileConfiguration c, String key, long autoBytes) {
        Object value = c.get(key);
        if (value == null) return autoBytes;
        if (value instanceof Number n) {
            int mib = n.intValue();
            if (mib < 1 || mib > 8192) throw new IllegalArgumentException(key + " must be auto or 1..8192");
            return (long) mib << 20;
        }
        String raw = value.toString().trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty() || raw.equals("auto")) return autoBytes;
        try {
            int mib = Integer.parseInt(raw);
            if (mib >= 1 && mib <= 8192) return (long) mib << 20;
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(key + " must be auto or 1..8192");
    }

    private static int compressionLevel(FileConfiguration c, String key, boolean reusePaperOnDefault, int fallback) {
        Object value = c.get(key);
        if (value == null) return fallback;
        if (value instanceof Number n) {
            int level = n.intValue();
            if (level < -1 || level > 9) throw new IllegalArgumentException(key + " must be -1..9");
            return level;
        }
        String raw = value.toString().trim().toLowerCase(Locale.ROOT);
        if (raw.isEmpty()) return fallback;
        if (raw.equals("default")) return reusePaperOnDefault ? PAPER_COMPRESSION : Deflater.DEFAULT_COMPRESSION;
        if (reusePaperOnDefault && raw.equals("paper")) return PAPER_COMPRESSION;
        try {
            int level = Integer.parseInt(raw);
            if (level >= -1 && level <= 9) return level;
        } catch (NumberFormatException ignored) {
        }
        throw new IllegalArgumentException(key + " must be default or -1..9");
    }

    private static int optionalNumber(FileConfiguration c, String key, int min, int max, int fallback) {
        if (!c.contains(key)) return fallback;
        return number(c, key, min, max);
    }

    private static int number(FileConfiguration c, String key, int min, int max) {
        if (!c.isInt(key) || c.getInt(key) < min || c.getInt(key) > max) {
            throw new IllegalArgumentException(key + " must be " + min + ".." + max);
        }
        return c.getInt(key);
    }
}
