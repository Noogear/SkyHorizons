package dev.skyhorizons.platform;

import dev.skyhorizons.core.ChunkKeys;
import dev.skyhorizons.core.MetricsSnapshot;
import dev.skyhorizons.core.PluginConfig;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

final class PlatformUtilsTest {
    private record Pt(int x, int z) {}

    @Test
    void forEachUniqueChunkDeduplicatesPositiveAndNegativeCoords() {
        List<Long> seen = new ArrayList<>();
        PlatformListeners.forEachUniqueChunk(List.<Pt>of(), Pt::x, Pt::z, (cx, cz) -> seen.add(ChunkKeys.pack(cx, cz)));
        assertEquals(List.of(), seen);

        PlatformListeners.forEachUniqueChunk(List.of(new Pt(5, 9)), Pt::x, Pt::z, (cx, cz) -> seen.add(ChunkKeys.pack(cx, cz)));
        assertEquals(List.of(ChunkKeys.pack(0, 0)), seen);

        seen.clear();
        List<Pt> batch = List.of(
            new Pt(0, 0),
            new Pt(15, 15),     // same chunk (0, 0)
            new Pt(-1, -1),     // chunk (-1, -1)
            new Pt(-16, -2),    // same chunk (-1, -1)
            new Pt(16, -17),    // chunk (1, -2)
            new Pt(31, -32)     // same chunk (1, -2)
        );
        PlatformListeners.forEachUniqueChunk(batch, Pt::x, Pt::z, (cx, cz) -> seen.add(ChunkKeys.pack(cx, cz)));
        assertEquals(
            List.of(ChunkKeys.pack(0, 0), ChunkKeys.pack(-1, -1), ChunkKeys.pack(1, -2)),
            seen
        );
    }

    @Test
    void statsPresenterSortsCapsAndFormatsWritableBytesAndDays() {
        var plain = PlainTextComponentSerializer.plainText();
        List<MetricsSnapshot.PlayerSnapshot> players = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            players.add(new MetricsSnapshot.PlayerSnapshot(
                String.format("P%02d", i), "world", 32, 8, 32,
                i * 10, i, 0, 65536, 1024, 15, i == 3, "direct(z)", 0, i != 3
            ));
        }
        String rendered = plain.serialize(StatsPresenter.formatPlayerList(players));
        String[] lines = rendered.split("\n");
        assertEquals(StatsPresenter.MAX_PLAYERS_SHOWN + 2, lines.length);
        assertTrue(lines[0].contains("(10/12)"));
        assertTrue(lines[1].contains("P03"));
        assertTrue(lines[1].contains("(fallback)"));
        assertTrue(lines[1].contains("[writable=false]"));
        assertTrue(lines[2].contains("P11"));
        assertTrue(lines[lines.length - 1].contains("... and 2 more"));

        String singleUnwritable = plain.serialize(StatsPresenter.formatPlayer(players.get(3)));
        assertTrue(singleUnwritable.contains("writable=false"));

        assertEquals("512B", StatsPresenter.formatBytes(512));
        assertEquals("2.0KiB", StatsPresenter.formatBytes(2048));
        assertEquals("1.50MiB", StatsPresenter.formatBytes(1572864L));
        assertEquals("2.00GiB", StatsPresenter.formatBytes(2L * 1024L * 1024L * 1024L));

        assertEquals("0s", StatsPresenter.formatDuration(0));
        assertEquals("1h1m1s", StatsPresenter.formatDuration(3661));
        assertEquals("2d3h4m", StatsPresenter.formatDuration(2 * 86400L + 3 * 3600L + 4 * 60L + 5L));
    }

    @Test
    void pluginConfigReadsTemplateLevelAndIgnoresLegacyAirLevel() {
        YamlConfiguration defaults = new YamlConfiguration();
        defaults.set("compression.template-level", 9);

        YamlConfiguration cfgYml = new YamlConfiguration();
        cfgYml.setDefaults(defaults);
        cfgYml.set("horizon-distance", 32);
        cfgYml.set("workers", 2);
        cfgYml.set("compression.chunk-level", "default");
        cfgYml.set("compression.air-level", 4);
        cfgYml.set("cache.max-mib", 128);
        cfgYml.set("cache.ttl-seconds", 1200);
        cfgYml.set("refresh.delta-interval-ticks", 20);
        cfgYml.set("refresh.delta-max-blocks", 64);
        cfgYml.set("refresh.hot-refresh-seconds", 15);
        cfgYml.set("refresh.quiet-reset-seconds", 60);
        cfgYml.set("pacing.real-chunks-per-tick", 6);
        cfgYml.set("pacing.empty-chunks-per-tick", 32);
        cfgYml.set("pacing.player-mib-per-second", 4);
        cfgYml.set("pacing.global-mib-per-second", 128);
        cfgYml.set("bedrock-skip", true);

        assertEquals(9, PluginConfig.read(cfgYml).templateCompressionLevel());

        cfgYml.set("compression.template-level", 7);
        assertEquals(7, PluginConfig.read(cfgYml).templateCompressionLevel());
    }

    @Test
    void nmsBridgesResolveNative26_3Implementations() {
        assertNotNull(dev.skyhorizons.nms.NmsBridge.INSTANCE);
        assertEquals("dev.skyhorizons.nms.v26_3.Bridge26_3",
            dev.skyhorizons.nms.NmsBridge.INSTANCE.getClass().getName());
    }
}
