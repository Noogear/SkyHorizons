package dev.skyhorizons;

import org.bukkit.configuration.file.FileConfiguration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

record Settings(int distance, int workers, Set<String> disabled, boolean stripLogic, boolean stripFar,
                long maxBytes, long ttl, long cooldown, int real, int air, long playerRate, long globalRate,
                boolean bedrockSkip) {
    private static final Map<String, Integer> DISTANCES = new HashMap<>();
    static {
        for (int i = 2; i <= 96; i++) DISTANCES.put("skyhorizons.distance." + i, i);
    }

    static int distanceFor(String permission) {
        return DISTANCES.getOrDefault(permission, 0);
    }

    static Settings read(FileConfiguration c) {
        return new Settings(number(c, "horizon-distance", 2, 96), number(c, "workers", 1, 16),
            Set.copyOf(c.getStringList("disabled-worlds")), c.getBoolean("strip.non-rendered-containers"),
            c.getBoolean("strip.far-be-nbt"), (long) number(c, "cache.max-mib", 1, 8192) << 20,
            number(c, "cache.ttl-seconds", 1, 86400) * 1_000_000_000L,
            number(c, "cache.dirty-cooldown-seconds", 0, 3600) * 1_000_000_000L,
            number(c, "pacing.real-chunks-per-tick", 1, 128), number(c, "pacing.empty-chunks-per-tick", 1, 512),
            (long) number(c, "pacing.player-mib-per-second", 1, 8192) << 20,
            (long) number(c, "pacing.global-mib-per-second", 1, 8192) << 20, c.getBoolean("bedrock-skip"));
    }

    private static int number(FileConfiguration c, String key, int min, int max) {
        if (!c.isInt(key) || c.getInt(key) < min || c.getInt(key) > max)
            throw new IllegalArgumentException(key + " must be " + min + ".." + max);
        return c.getInt(key);
    }
}
