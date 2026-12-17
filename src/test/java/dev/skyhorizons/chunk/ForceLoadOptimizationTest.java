package dev.skyhorizons.chunk;

import dev.skyhorizons.Settings;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class ForceLoadOptimizationTest {

    private static YamlConfiguration loadDefaultConfig() {
        var stream = Settings.class.getResourceAsStream("/config.yml");
        assertNotNull(stream, "config.yml should be on test classpath");
        return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
    }

    @Test
    void chunkUnsavedVarHandleResolvesOnChunkAccess() throws Exception {
        VarHandle vh = MethodHandles.privateLookupIn(ChunkAccess.class, MethodHandles.lookup())
            .findVarHandle(ChunkAccess.class, "unsaved", boolean.class);
        assertNotNull(vh);
        assertEquals(boolean.class, vh.varType());
    }

    @Test
    void lightPendingRetryIsOneSecondAndShorterThanDefaultRetry() {
        assertEquals(1_000_000_000L, ChunkSource.LIGHT_PENDING_RETRY);
        assertTrue(ChunkSource.LIGHT_PENDING_RETRY < ChunkSource.RETRY);
    }

    @Test
    void liveCapturesConfigDefaultsAndBoundsWork() {
        YamlConfiguration cfg = loadDefaultConfig();
        Settings defaults = Settings.read(cfg);
        assertEquals(16, defaults.liveCaptures());
        assertEquals(15_000_000_000L, defaults.refresh().hotRefreshNs());

        // Missing key falls back to 16 for backward compatibility with existing configs
        cfg.set("pacing.live-captures-per-tick", null);
        assertEquals(16, Settings.read(cfg).liveCaptures());

        // Valid bounds: 0 (disk-first for clean loaded chunks) .. 128
        cfg.set("pacing.live-captures-per-tick", 0);
        assertEquals(0, Settings.read(cfg).liveCaptures());
        cfg.set("pacing.live-captures-per-tick", 128);
        assertEquals(128, Settings.read(cfg).liveCaptures());

        // Out-of-range values rejected
        cfg.set("pacing.live-captures-per-tick", -1);
        assertThrows(IllegalArgumentException.class, () -> Settings.read(cfg));
        cfg.set("pacing.live-captures-per-tick", 129);
        assertThrows(IllegalArgumentException.class, () -> Settings.read(cfg));
    }
}
