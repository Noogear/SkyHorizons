package dev.skyhorizons;


import dev.skyhorizons.chunk.*;
import dev.skyhorizons.stream.*;
import dev.skyhorizons.farplayer.*;
import dev.skyhorizons.nms.*;
import dev.skyhorizons.integration.*;
import dev.skyhorizons.command.*;
import dev.skyhorizons.listener.*;

import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import net.minecraft.world.level.chunk.DataLayer;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.*;

class HorizonsCoreTest {
    @Test void permissionLookupOnlyRecognizesConfiguredRange() {
        for (int i = 2; i <= 96; i++) assertEquals(i, Settings.distanceFor("skyhorizons.distance." + i));
        for (String suffix : List.of("", "*", "-3", "97", "32.foo", "1", "9999999999999"))
            assertEquals(0, Settings.distanceFor("skyhorizons.distance." + suffix));
        assertEquals(0, Settings.distanceFor("other.distance.32"));
    }

    @Test void permissionTrackerFallsBackGracefullyWithoutLuckPerms() {
        var tracker = new PermissionTracker(null, id -> {}, () -> {});
        tracker.refreshProvider(true);
        assertFalse(tracker.eventDriven());
        tracker.close();
    }

    @Test
    void compressionSettingsReusePaperDefaultAndAllowOverrides() {
        var cfg = new org.bukkit.configuration.file.YamlConfiguration();
        cfg.set("horizon-distance", 32);
        cfg.set("workers", 2);
        cfg.set("strip.non-rendered-containers", true);
        cfg.set("strip.far-be-nbt", true);
        cfg.set("cache.max-mib", 128);
        cfg.set("cache.ttl-seconds", 1200);
        cfg.set("refresh.delta-interval-ticks", 15);
        cfg.set("refresh.delta-max-blocks", 64);
        cfg.set("refresh.hot-refresh-seconds", 15);
        cfg.set("refresh.quiet-reset-seconds", 90);
        cfg.set("pacing.real-chunks-per-tick", 6);
        cfg.set("pacing.empty-chunks-per-tick", 32);
        cfg.set("pacing.player-mib-per-second", 4);
        cfg.set("pacing.global-mib-per-second", 128);
        cfg.set("bedrock-skip", true);

        // Omitted compression section (with Bukkit defaults attached) defaults to paper + air-level 9
        var embedded = new org.bukkit.configuration.file.YamlConfiguration();
        embedded.set("compression.chunk-level", "default");
        embedded.set("compression.air-level", 9);
        cfg.setDefaults(embedded);
        var defaults = Settings.read(cfg);
        assertEquals(Settings.PAPER_COMPRESSION, defaults.chunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.DEFAULT_COMPRESSION, defaults.resolveChunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.BEST_COMPRESSION, defaults.airCompressionLevel());

        // Explicit overrides work cleanly
        cfg.set("compression.chunk-level", 4);
        cfg.set("compression.air-level", "default");
        var custom = Settings.read(cfg);
        assertEquals(4, custom.resolveChunkCompressionLevel());
        assertEquals(java.util.zip.Deflater.DEFAULT_COMPRESSION, custom.airCompressionLevel());

        // Raw pacing defaults to auto: max(player*8, 32 MiB/s) and max(global*2, 256 MiB/s)
        assertEquals(32L << 20, custom.effectivePlayerRate(true));
        assertEquals(256L << 20, custom.effectiveGlobalRate(true));
        assertEquals(4L << 20, custom.effectivePlayerRate(false));
        assertEquals(128L << 20, custom.effectiveGlobalRate(false));

        cfg.set("pacing.raw-player-mib-per-second", 64);
        cfg.set("pacing.raw-global-mib-per-second", 512);
        var rawCustom = Settings.read(cfg);
        assertEquals(64L << 20, rawCustom.effectivePlayerRate(true));
        assertEquals(512L << 20, rawCustom.effectiveGlobalRate(true));

        // Raw deferred ChunkFrame avoids double-counting packet + wire bytes
        var rawFrame = new ChunkFrame(null, 40000, -1, 1, new byte[40000], 12345L, true);
        assertEquals(40000 + 256, rawFrame.weight());

        // Strip lists fall back to defaults when strip.yml is absent, normalize IDs, and allow explicit empty overrides
        assertEquals(Settings.Strip.DEFAULT_LOGIC, defaults.strip().logicBlocks());
        assertEquals(Settings.Strip.DEFAULT_FAR, defaults.strip().farBlocks());
        assertEquals(Settings.Strip.DEFAULT_NO_TAG, defaults.strip().noTagBlocks());
        var stripYaml = new org.bukkit.configuration.file.YamlConfiguration();
        stripYaml.set("non-rendered-blocks", List.of("minecraft:HOPPER", " barrel "));
        stripYaml.set("far-be-blocks", List.of());
        stripYaml.set("no-tag-blocks", List.of("minecraft:ender_chest"));
        var stripCustom = Settings.read(cfg, stripYaml);
        assertEquals(Set.of("hopper", "barrel"), stripCustom.strip().logicBlocks());
        assertTrue(stripCustom.strip().farBlocks().isEmpty());
        assertEquals(Set.of("ender_chest"), stripCustom.strip().noTagBlocks());

        // Out-of-range rejected
        cfg.set("compression.chunk-level", 12);
        assertThrows(IllegalArgumentException.class, () -> Settings.read(cfg));
    }

    @Test void statsFormatterRendersOverviewAndCapsPlayerList() {
        var plain = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
        var snap = new StatsFormatter.GlobalSnapshot(
            754, "raw/velocity", 32, 32L << 20, 256L << 20, true,
            new StatsFormatter.WorldSummary(List.of("world (anti-xray)", "skyblock"), List.of("resource_world")),
            19_293_798L, 128L << 20, 420, 942, 58, 4, 256,
            1520, 8430, 9950, 0, 67_318_579L, 312, 89, 12, 18, 1, true, 12, 24);
        var lines = StatsFormatter.formatOverview(snap);
        assertEquals(6, lines.size());
        assertTrue(plain.serialize(lines.get(0)).contains("12m 34s"));
        assertTrue(plain.serialize(lines.get(1)).contains("raw/velocity"));
        assertTrue(plain.serialize(lines.get(2)).contains("world (anti-xray)"));
        assertTrue(plain.serialize(lines.get(2)).contains("resource_world"));
        assertTrue(plain.serialize(lines.get(3)).contains("94.2% hit"));
        assertTrue(plain.serialize(lines.get(4)).contains("100.0% direct"));
        assertTrue(plain.serialize(lines.get(5)).contains("congested(fallback)=1"));

        // Empty players list
        assertEquals(1, StatsFormatter.formatPlayers(List.of()).size());

        // 15 players -> capped to 10 + header + overflow hint; congested player sorted first
        List<StatsFormatter.PlayerSnapshot> players = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            players.add(new StatsFormatter.PlayerSnapshot(
                "Player" + i, "skyblock", 32, 8, 32, 100 + i, i, 0, 2,
                "direct(raw)", 131072, 16384, 24, i == 7, true));
        }
        var pLines = StatsFormatter.formatPlayers(players);
        assertEquals(12, pLines.size()); // header + 10 players + "... and 5 more"
        assertTrue(plain.serialize(pLines.get(1)).startsWith("Player7"));
        assertTrue(plain.serialize(pLines.get(1)).contains("[FALLBACK]"));
        assertTrue(plain.serialize(pLines.get(11)).contains("and 5 more"));

        assertEquals("0s", StatsFormatter.formatUptime(0));
        assertEquals("1h 1m 1s", StatsFormatter.formatUptime(3661));
        assertEquals("512 B", StatsFormatter.formatBytes(512));
        assertEquals("2.0 KiB", StatsFormatter.formatBytes(2048));
    }

}
