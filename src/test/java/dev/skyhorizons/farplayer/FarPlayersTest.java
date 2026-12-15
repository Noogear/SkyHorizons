package dev.skyhorizons.farplayer;

import dev.skyhorizons.Settings;

import dev.skyhorizons.chunk.*;
import dev.skyhorizons.stream.*;
import dev.skyhorizons.farplayer.*;
import dev.skyhorizons.nms.*;
import dev.skyhorizons.integration.*;
import dev.skyhorizons.command.*;
import dev.skyhorizons.listener.*;

import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.protocol.game.*;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.phys.Vec3;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.StreamSupport;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FarPlayersTest {
    private static final Settings.FarPlayers CFG = new Settings.FarPlayers(true, 16, 512, 40);

    private static EmbeddedChannel newChannelWithTracker(FarPlayerTracker tracker, List<Object> outbound) {
        return new EmbeddedChannel(
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    outbound.add(msg);
                    promise.trySuccess();
                }
            },
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    if (msg instanceof ClientboundAddEntityPacket add) {
                        var remove = tracker.onOutboundAddEntity(add);
                        if (remove != null) {
                            ctx.write(FarPlayerPackets.bundle(List.of(remove, add)), promise);
                            return;
                        }
                    } else if (msg instanceof ClientboundRemoveEntitiesPacket rem) {
                        tracker.onOutboundRemoveEntities(rem);
                    } else if (msg instanceof ClientboundPlayerInfoRemovePacket rem) {
                        tracker.onOutboundPlayerInfoRemove(ctx, rem);
                    }
                    ctx.write(msg, promise);
                }
            }
        );
    }

    private static void grantProfile(FarPlayerTracker tracker, UUID... uuids) {
        // Use a lightweight packet via ClientboundPlayerInfoUpdatePacket's reflection-free test path?
        // Actually we can verify PlayerInfoUpdate via reflection or package helper; let's call helper directly.
        // Here we feed synthetic ClientboundPlayerInfoRemovePacket and verify profile gating via test helper.
        for (UUID id : uuids) {
            tracker.addKnownProfileForTest(id);
        }
    }

    @Test void zeroExtraRemovePacketsOnNativeAddRemoveAndCrossDimensionRespawn() {
        var ids = new AtomicInteger(50_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID targetA = UUID.randomUUID();
            UUID targetB = UUID.randomUUID();
            UUID targetC = UUID.randomUUID();
            grantProfile(tracker, targetA, targetB, targetC);

            // 1. Native AddEntity for a player that NEVER had a replica -> 0 extra RemoveEntities!
            ch.writeOutbound(new ClientboundAddEntityPacket(
                101, targetA, 10, 64, 10, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0
            ));
            assertEquals(1, outbound.size(), "Only native AddEntity should be forwarded");
            assertInstanceOf(ClientboundAddEntityPacket.class, outbound.getFirst());
            assertEquals(0, tracker.removePacketsSent(), "Must not emit RemoveEntities when no replica existed");
            assertTrue(tracker.isNativeTracked(targetA));
            outbound.clear();

            // 2. Native RemoveEntities for targetA -> 0 extra RemoveEntities!
            ch.writeOutbound(new ClientboundRemoveEntitiesPacket(101));
            assertEquals(1, outbound.size(), "Only original vanilla RemoveEntities should pass through");
            assertEquals(0, tracker.removePacketsSent());
            assertFalse(tracker.isNativeTracked(targetA));
            outbound.clear();

            // 3. PlayerInfoRemove for targetC (never spawned as replica) -> 0 extra RemoveEntities!
            ch.writeOutbound(new ClientboundPlayerInfoRemovePacket(List.of(targetC)));
            assertEquals(1, outbound.size());
            assertEquals(0, tracker.removePacketsSent());
            outbound.clear();

            // 4. Spawn 2 replicas (targetA at 180 blocks, targetB at 260 blocks), then cross-dimension respawn.
            index.putSynthetic(targetA, world, 180, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(targetB, world, 260, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertEquals(2, tracker.activeCount());
            assertEquals(0, tracker.removePacketsSent());
            outbound.clear();

            // Cross-dimension respawn (clientClearsEntities = true) -> MUST emit 0 RemoveEntities!
            tracker.reset(ctx, true, false);
            assertEquals(0, tracker.activeCount());
            assertTrue(outbound.isEmpty(), "Cross-dimension reset must emit 0 RemoveEntities");
            assertEquals(0, tracker.removePacketsSent());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void seamlessNativeHandoffEmitsExactlyOneRemoveBeforeAddEntity() {
        var ids = new AtomicInteger(60_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            var snap = index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertTrue(tracker.isReplicaActive(target));
            assertEquals(1, outbound.size());
            assertInstanceOf(ClientboundBundlePacket.class, outbound.getFirst());
            outbound.clear();

            // Target walks into native tracking range -> vanilla sends AddEntity(realId=202).
            ch.writeOutbound(new ClientboundAddEntityPacket(
                202, target, 40, 64, 0, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0
            ));
            assertEquals(1, outbound.size(), "Expected atomic BundlePacket(RemoveEntities(replicaId), native AddEntity)");
            var handoffBundle = assertInstanceOf(ClientboundBundlePacket.class, outbound.getFirst());
            List<Object> handoffSubs = new ArrayList<>();
            handoffBundle.subPackets().forEach(handoffSubs::add);
            assertEquals(2, handoffSubs.size());
            var rem = assertInstanceOf(ClientboundRemoveEntitiesPacket.class, handoffSubs.get(0));
            assertEquals(1, rem.entityIds().size());
            assertEquals(snap.replicaId(), rem.entityIds().getInt(0));
            assertInstanceOf(ClientboundAddEntityPacket.class, handoffSubs.get(1));
            assertFalse(tracker.isReplicaActive(target));
            assertTrue(tracker.isNativeTracked(target));
            assertEquals(1, tracker.removePacketsSent());
            outbound.clear();

            // Next sync while native is tracked -> must NOT spawn replica and must NOT emit any RemoveEntities!
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            assertTrue(outbound.isEmpty());
            assertEquals(1, tracker.removePacketsSent());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void sameDimensionResetAndOutOfRangeDespawnsAreBatchedIntoSingleRemovePacket() {
        var ids = new AtomicInteger(70_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID t1 = UUID.randomUUID(), t2 = UUID.randomUUID(), t3 = UUID.randomUUID();
            grantProfile(tracker, t1, t2, t3);

            index.putSynthetic(t1, world, 150, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(t2, world, 200, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(t3, world, 250, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertEquals(3, tracker.activeCount());
            outbound.clear();

            // Same-dimension reset -> exactly 1 batched RemoveEntities containing all 3 replica IDs.
            tracker.reset(ctx, false, false);
            assertEquals(1, outbound.size());
            var rem = assertInstanceOf(ClientboundRemoveEntitiesPacket.class, outbound.getFirst());
            assertEquals(3, rem.entityIds().size());
            assertEquals(1, tracker.removePacketsSent());
            outbound.clear();

            // Calling reset again when empty -> 0 packets!
            tracker.reset(ctx, false, false);
            assertTrue(outbound.isEmpty());
            assertEquals(1, tracker.removePacketsSent());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void lodCadenceDeadbandAndRelativeMovePacketsSaveBandwidth() {
        var ids = new AtomicInteger(80_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID near = UUID.randomUUID(); // 150 blocks -> Tier 1 (5 ticks)
            UUID mid = UUID.randomUUID();  // 280 blocks -> Tier 2 (10 ticks)
            UUID far = UUID.randomUUID();  // 420 blocks -> Tier 3 (20 ticks)
            grantProfile(tracker, near, mid, far);

            index.putSynthetic(near, world, 150, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(mid, world, 280, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(far, world, 420, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 0, CFG);
            assertEquals(3, tracker.activeCount());
            outbound.clear();

            // Stationary + sub-deadband jitter (< 0.25 blocks, < 4 deg) at tick 5 -> 0 packets!
            index.putSynthetic(near, world, 150.10, 64, 0.05, 1.0f, 0.5f, 1.0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertTrue(outbound.isEmpty(), "Sub-deadband jitter must send 0 packets");

            // Normal move (2 blocks) for all 3 targets at tick 10:
            // near (tier 1) & mid (tier 2) update with compact MoveEntity.Pos; far (tier 3, next=20) skipped!
            index.putSynthetic(near, world, 152.0, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(mid, world, 282.0, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(far, world, 422.0, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            assertEquals(2, outbound.size(), "Only Tier 1 and Tier 2 should update at tick 10");
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, outbound.get(0));
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, outbound.get(1));
            outbound.clear();

            // Teleport jump (>= 8 blocks) for near at tick 15 -> falls back to EntityPositionSyncPacket.
            index.putSynthetic(near, world, 170.0, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 15, CFG);
            assertEquals(1, outbound.size());
            assertInstanceOf(ClientboundEntityPositionSyncPacket.class, outbound.getFirst());
            outbound.clear();

            // Tick 20 -> far (Tier 3) finally updates with compact MoveEntity.Pos.
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 20, CFG);
            assertEquals(1, outbound.size());
            assertInstanceOf(ClientboundMoveEntityPacket.Pos.class, outbound.getFirst());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void replicaInteractionIsBlockedWhileRealEntityPassesThrough() {
        var ids = new AtomicInteger(90_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            var snap = index.putSynthetic(target, world, 180, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);

            assertTrue(tracker.isReplicaInteraction(new ServerboundAttackPacket(snap.replicaId())));
            assertTrue(tracker.isReplicaInteraction(
                new ServerboundInteractPacket(snap.replicaId(), InteractionHand.MAIN_HAND, Vec3.ZERO, false)));
            assertFalse(tracker.isReplicaInteraction(new ServerboundAttackPacket(42)));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void spatialIndexRespectsMaxPerViewerHiddenAndUnknownProfiles() {
        var ids = new AtomicInteger(95_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();

            // 20 targets at 100..290 blocks; target 0 is hidden, target 1 has no known profile.
            List<UUID> targets = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                UUID id = UUID.randomUUID();
                targets.add(id);
                if (i != 1) grantProfile(tracker, id);
                index.putSynthetic(id, world, 100 + i * 10, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            }
            tracker.setHidden(targets.get(0), true);
            // Also index viewer itself to ensure self is never spawned.
            grantProfile(tracker, viewer);
            index.putSynthetic(viewer, world, 0, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);

            var capCfg = new Settings.FarPlayers(true, 16, 512, 40);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, capCfg);
            assertEquals(16, tracker.activeCount());
            assertFalse(tracker.isReplicaActive(viewer));
            assertFalse(tracker.isReplicaActive(targets.get(0)), "Hidden target must not spawn");
            assertFalse(tracker.isReplicaActive(targets.get(1)), "Target without known profile must not spawn");
            assertTrue(tracker.isReplicaActive(targets.get(2)), "Nearest eligible target must spawn");
            assertFalse(tracker.isReplicaActive(targets.get(19)), "Farthest target beyond cap must not spawn");
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void configYmlParsesFarPlayersDefaults() {
        try (var stream = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(stream);
            var yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
            Settings settings = Settings.read(yaml);
            assertTrue(settings.farPlayers().enabled());
            assertEquals(16, settings.farPlayers().maxPerViewer());
            assertEquals(512, settings.farPlayers().maxDistance());
            assertEquals(40, settings.farPlayers().slowSampleTicks());
        } catch (Exception e) {
            fail(e);
        }
    }

    @Test void bundleAddEntityAndRemoveEntitiesNeverEmitExtraEvictionPackets() {
        var ids = new AtomicInteger(99_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        // Mirror NativeBridge.observeBundle + observe exact ordering:
        // write RemoveEntities(replicaId) BEFORE forwarding the bundle containing AddEntity(realId).
        EmbeddedChannel ch = new EmbeddedChannel(
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    outbound.add(msg);
                    promise.trySuccess();
                }
            },
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    if (msg instanceof ClientboundBundlePacket bundle) {
                        List<net.minecraft.network.protocol.Packet<? super ClientGamePacketListener>> rewritten = null;
                        int idx = 0;
                        for (var sub : bundle.subPackets()) {
                            ClientboundRemoveEntitiesPacket remove = null;
                            if (sub instanceof ClientboundAddEntityPacket add) remove = tracker.onOutboundAddEntity(add);
                            else if (sub instanceof ClientboundRemoveEntitiesPacket rem) tracker.onOutboundRemoveEntities(rem);
                            else if (sub instanceof ClientboundPlayerInfoRemovePacket rem) tracker.onOutboundPlayerInfoRemove(ctx, rem);
                            if (remove != null && rewritten == null) {
                                rewritten = new ArrayList<>();
                                int i = 0;
                                for (var prev : bundle.subPackets()) {
                                    if (i++ == idx) break;
                                    rewritten.add(prev);
                                }
                            }
                            if (rewritten != null) {
                                if (remove != null) rewritten.add(remove);
                                rewritten.add(sub);
                            }
                            idx++;
                        }
                        ctx.write(rewritten == null ? bundle : new ClientboundBundlePacket(rewritten), promise);
                        return;
                    }
                    ctx.write(msg, promise);
                }
            }
        );
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID targetWithReplica = UUID.randomUUID();
            UUID targetWithoutReplica = UUID.randomUUID();
            grantProfile(tracker, targetWithReplica, targetWithoutReplica);

            var snap = index.putSynthetic(targetWithReplica, world, 150, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            outbound.clear();

            // Bundle with AddEntity for targetWithoutReplica -> MUST NOT emit any RemoveEntities!
            var addNoReplica = new ClientboundAddEntityPacket(
                301, targetWithoutReplica, 20, 64, 0, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0);
            ch.writeOutbound(new ClientboundBundlePacket(List.of(addNoReplica)));
            assertEquals(1, outbound.size(), "Bundle for non-replica player must emit 0 extra RemoveEntities");
            assertInstanceOf(ClientboundBundlePacket.class, outbound.getFirst());
            assertEquals(0, tracker.removePacketsSent());
            outbound.clear();

            // Bundle with AddEntity for targetWithReplica -> inserts RemoveEntities(replicaId) atomically inside the same bundle before AddEntity.
            var addWithReplica = new ClientboundAddEntityPacket(
                302, targetWithReplica, 30, 64, 0, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0);
            ch.writeOutbound(new ClientboundBundlePacket(List.of(addWithReplica)));
            assertEquals(1, outbound.size());
            var outBundle = assertInstanceOf(ClientboundBundlePacket.class, outbound.getFirst());
            List<Object> subList = new ArrayList<>();
            outBundle.subPackets().forEach(subList::add);
            assertEquals(2, subList.size());
            var rem = assertInstanceOf(ClientboundRemoveEntitiesPacket.class, subList.get(0));
            assertEquals(List.of(snap.replicaId()), rem.entityIds());
            assertSame(addWithReplica, subList.get(1));
            assertEquals(1, tracker.removePacketsSent());
            outbound.clear();

            // Repeated syncs while both are native -> 0 packets, 0 extra RemoveEntities.
            for (int t = 10; t <= 40; t += 5) {
                tracker.sync(ctx, index, viewer, world, 0, 0, 512, t, CFG);
            }
            assertTrue(outbound.isEmpty());
            assertEquals(1, tracker.removePacketsSent());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void scaleAttributeZeroCostAtDefaultAndTracksChangesAndReset() {
        var ids = new AtomicInteger(101_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            // Default scale 1.0 -> NO UpdateAttributesPacket in initial bundle.
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true, 1.0, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 0, CFG);
            var bundle = assertInstanceOf(ClientboundBundlePacket.class, outbound.getFirst());
            for (var sub : bundle.subPackets()) {
                assertFalse(sub instanceof ClientboundUpdateAttributesPacket,
                    "Default scale 1.0 must not send UpdateAttributesPacket");
            }
            outbound.clear();

            // Change scale 1.0 -> 2.5 -> sends exactly 1 UpdateAttributesPacket with base 2.5.
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true, 2.5, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertEquals(1, outbound.size());
            var attr = assertInstanceOf(ClientboundUpdateAttributesPacket.class, outbound.getFirst());
            assertEquals(1, attr.getValues().size());
            assertEquals(2.5, attr.getValues().getFirst().base(), 1e-6);
            outbound.clear();

            // Tiny noise (2.5 -> 2.505, < 0.01 deadband) -> 0 packets.
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true, 2.505, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            assertTrue(outbound.isEmpty(), "Sub-deadband scale jitter must send 0 packets");

            // Reset scale 2.5 -> 1.0 -> sends UpdateAttributesPacket(1.0) so client does not stay giant.
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true, 1.0, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 15, CFG);
            assertEquals(1, outbound.size());
            var resetAttr = assertInstanceOf(ClientboundUpdateAttributesPacket.class, outbound.getFirst());
            assertEquals(1.0, resetAttr.getValues().getFirst().base(), 1e-6);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void neverProducesDuplicatePlayerEntitiesAcrossFullLifecycle() {
        var ids = new AtomicInteger(105_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        Map<Integer, UUID> eidToUuid = new HashMap<>();
        Map<UUID, Set<Integer>> uuidToEids = new HashMap<>();

        java.util.function.Consumer<Object> applyClientPacket = msg -> {
            List<?> list = msg instanceof ClientboundBundlePacket b
                ? StreamSupport.stream(b.subPackets().spliterator(), false).toList()
                : List.of(msg);
            for (Object sub : list) {
                if (sub instanceof ClientboundAddEntityPacket add && add.getType() == EntityTypes.PLAYER) {
                    eidToUuid.put(add.getId(), add.getUUID());
                    uuidToEids.computeIfAbsent(add.getUUID(), k -> new HashSet<>()).add(add.getId());
                    assertTrue(uuidToEids.get(add.getUUID()).size() <= 1,
                        "Duplicate player entity detected for UUID " + add.getUUID() + ": " + uuidToEids.get(add.getUUID()));
                } else if (sub instanceof ClientboundRemoveEntitiesPacket rem) {
                    for (int i = 0; i < rem.entityIds().size(); i++) {
                        UUID u = eidToUuid.remove(rem.entityIds().getInt(i));
                        if (u != null) {
                            Set<Integer> s = uuidToEids.get(u);
                            if (s != null) {
                                s.remove(rem.entityIds().getInt(i));
                                if (s.isEmpty()) uuidToEids.remove(u);
                            }
                        }
                    }
                }
            }
        };

        EmbeddedChannel ch = new EmbeddedChannel(
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    applyClientPacket.accept(msg);
                    promise.trySuccess();
                }
            },
            new ChannelDuplexHandler() {
                @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                    if (msg instanceof ClientboundBundlePacket b) {
                        List<net.minecraft.network.protocol.Packet<? super ClientGamePacketListener>> rewritten = new ArrayList<>();
                        for (var sub : b.subPackets()) {
                            if (sub instanceof ClientboundAddEntityPacket add) {
                                var remove = tracker.onOutboundAddEntity(add);
                                if (remove != null) rewritten.add(remove);
                            } else if (sub instanceof ClientboundRemoveEntitiesPacket rem) {
                                tracker.onOutboundRemoveEntities(rem);
                            }
                            rewritten.add(sub);
                        }
                        ctx.write(new ClientboundBundlePacket(rewritten), promise);
                        return;
                    } else if (msg instanceof ClientboundAddEntityPacket add) {
                        var remove = tracker.onOutboundAddEntity(add);
                        if (remove != null) {
                            ctx.write(FarPlayerPackets.bundle(List.of(remove, add)), promise);
                            return;
                        }
                    } else if (msg instanceof ClientboundRemoveEntitiesPacket rem) {
                        tracker.onOutboundRemoveEntities(rem);
                    }
                    ctx.write(msg, promise);
                }
            }
        );
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            // Cycle 1: far spawn with custom scale
            index.putSynthetic(target, world, 180, 64, 0, 0f, 0f, 0f, true, 1.8, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 0, CFG);
            assertEquals(1, uuidToEids.get(target).size());

            // Cycle 2: native player enters via Bundle -> replica removed BEFORE native added (never 2!)
            ch.writeOutbound(new ClientboundBundlePacket(List.of(
                new ClientboundAddEntityPacket(501, target, 20, 64, 0, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0)
            )));
            assertEquals(Set.of(501), uuidToEids.get(target));

            // Cycle 3: sync while native tracked -> still strictly 1 (the real entity 501)
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertEquals(Set.of(501), uuidToEids.get(target));

            // Cycle 4: native leaves -> replica takes over cleanly
            ch.writeOutbound(new ClientboundRemoveEntitiesPacket(501));
            assertNull(uuidToEids.get(target));
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            assertEquals(1, uuidToEids.get(target).size());

            // Cycle 5: native enters directly (non-Bundle) -> replica removed BEFORE native added
            ch.writeOutbound(new ClientboundAddEntityPacket(502, target, 25, 64, 0, 0f, 0f, EntityTypes.PLAYER, 0, Vec3.ZERO, 0.0));
            assertEquals(Set.of(502), uuidToEids.get(target));

            // Cycle 6: /sh reload while native entity 502 is at 40 blocks (> MIN_FAR_DIST) must NOT duplicate UUID
            index.putSynthetic(target, world, 40, 64, 0, 0f, 0f, 0f, true, 1.0, 1L, 1L, false);
            tracker.despawnReplicas(ctx);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 15, CFG);
            assertEquals(Set.of(502), uuidToEids.get(target));
            assertTrue(tracker.isNativeTracked(target));
            assertFalse(tracker.isReplicaActive(target));

            // Dynamic min distance follows server playerTrackingRange & vanilla view distance without dead zones
            assertEquals(32.0 * 32.0, FarPlayerTracker.effectiveMinDistSq(128, 8), 1e-6);
            assertEquals(32.0 * 32.0, FarPlayerTracker.effectiveMinDistSq(48, 6), 1e-6);
            assertEquals(18.0 * 18.0, FarPlayerTracker.effectiveMinDistSq(24, 6), 1e-6);
            assertEquals(24.0 * 24.0, FarPlayerTracker.effectiveMinDistSq(128, 2), 1e-6);
            assertEquals(0.0, FarPlayerTracker.effectiveMinDistSq(0, 6), 1e-6);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void metadataUpdatesEmitOnlyChangedFields() {
        var ids = new AtomicInteger(105_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            // Spawn with standing pose, flags=0
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true,
                (byte) 0, (byte) 0, Pose.STANDING, (byte) 0x7f, HumanoidArm.RIGHT,
                1.0, 10L, 0L, false, FarPlayerIndex.EMPTY_EQUIPMENT);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 0, CFG);
            outbound.clear();

            // Sprint toggle: only flags changes (1 field, NOT all 5!)
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true,
                (byte) 0x08, (byte) 0, Pose.STANDING, (byte) 0x7f, HumanoidArm.RIGHT,
                1.0, 11L, 0L, false, FarPlayerIndex.EMPTY_EQUIPMENT);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            var meta1 = outbound.stream().filter(ClientboundSetEntityDataPacket.class::isInstance)
                .map(ClientboundSetEntityDataPacket.class::cast).findFirst().orElse(null);
            assertNotNull(meta1);
            assertEquals(1, meta1.packedItems().size(), "Only changed flags field should be sent");
            outbound.clear();

            // Crouch toggle: flags + pose change (2 fields, NOT all 5!)
            index.putSynthetic(target, world, 150, 64, 0, 0f, 0f, 0f, true,
                (byte) 0x02, (byte) 0, Pose.CROUCHING, (byte) 0x7f, HumanoidArm.RIGHT,
                1.0, 12L, 0L, false, FarPlayerIndex.EMPTY_EQUIPMENT);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            var meta2 = outbound.stream().filter(ClientboundSetEntityDataPacket.class::isInstance)
                .map(ClientboundSetEntityDataPacket.class::cast).findFirst().orElse(null);
            assertNotNull(meta2);
            assertEquals(2, meta2.packedItems().size(), "Only changed flags + pose fields should be sent");

            // Empty equipment spawn & diff must return null (zero packets)
            assertNull(FarPlayerPackets.equipmentSpawn(105_001, FarPlayerIndex.EMPTY_EQUIPMENT));
            assertNull(FarPlayerPackets.equipmentDiff(105_001, FarPlayerIndex.EMPTY_EQUIPMENT, FarPlayerIndex.EMPTY_EQUIPMENT));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void chunkGatingHysteresisImmediateHideAndCleanup() {
        var ids = new AtomicInteger(95_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID target = UUID.randomUUID();
            grantProfile(tracker, target);

            // Target at x=500 (chunk 31, 0), maxDistance=512, horizonBlocks=544
            var view = new ChunkView();
            long targetChunk = HorizonPacer.key(31, 0);
            index.putSynthetic(target, world, 500, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);

            // 1. Chunk not loaded yet -> must NOT spawn floating replica
            tracker.sync(ctx, index, viewer, world, 0, 0, 544, FarPlayerTracker.DEFAULT_MIN_DIST_SQ, view::hasChunk, 5, CFG);
            assertEquals(0, tracker.activeCount());
            assertTrue(outbound.isEmpty());

            // 2. Mark chunk delivered -> replica spawns
            view.markSent(targetChunk, 12345L, true);
            tracker.sync(ctx, index, viewer, world, 0, 0, 544, FarPlayerTracker.DEFAULT_MIN_DIST_SQ, view::hasChunk, 10, CFG);
            assertEquals(1, tracker.activeCount());
            assertEquals(1, outbound.size());
            outbound.clear();

            // 3. Hysteresis: target moves to x=520 (> maxDistance 512, <= 512 + 16 = 528) on loaded chunk 32 -> stays active
            view.markSent(HorizonPacer.key(32, 0), 12346L, true);
            index.putSynthetic(target, world, 520, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 544, FarPlayerTracker.DEFAULT_MIN_DIST_SQ, view::hasChunk, 30, CFG);
            assertEquals(1, tracker.activeCount(), "Active replica within exit hysteresis must stay spawned");
            outbound.clear();

            // 4. Chunk unload eviction: evictWithoutChunk removes replica whose chunk is no longer loaded
            assertTrue(tracker.evictWithoutChunk(ctx, pos -> false));
            assertEquals(0, tracker.activeCount());
            assertEquals(1, outbound.size());
            assertInstanceOf(ClientboundRemoveEntitiesPacket.class, outbound.getFirst());
            outbound.clear();

            // 5. Re-spawn inside enterMaxDistance, then immediate hide + hide->show race safety + cleanup
            index.putSynthetic(target, world, 500, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 544, FarPlayerTracker.DEFAULT_MIN_DIST_SQ, view::hasChunk, 40, CFG);
            assertEquals(1, tracker.activeCount());
            outbound.clear();

            // Hide -> Show before EventLoop runs despawnIfHidden: must NOT remove or re-hide
            tracker.setHidden(target, true);
            tracker.setHidden(target, false);
            tracker.despawnIfHidden(ctx, target);
            assertEquals(1, tracker.activeCount());
            assertFalse(tracker.isHiddenForTest(target));
            assertTrue(outbound.isEmpty());

            // Real hide: immediately despawns replica
            tracker.setHidden(target, true);
            tracker.despawnIfHidden(ctx, target);
            assertEquals(0, tracker.activeCount());
            assertEquals(1, outbound.size());
            assertInstanceOf(ClientboundRemoveEntitiesPacket.class, outbound.getFirst());
            assertTrue(tracker.isHiddenForTest(target));
            outbound.clear();

            // PlayerInfoRemove clears hiddenTargets entry
            ch.writeOutbound(new ClientboundPlayerInfoRemovePacket(List.of(target)));
            assertFalse(tracker.isHiddenForTest(target));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test void armSwingSyncsWithinTier1RespectsExpiryAndDeduplicates() {
        var ids = new AtomicInteger(98_000);
        var index = new FarPlayerIndex(w -> ids.incrementAndGet());
        var tracker = new FarPlayerTracker();
        List<Object> outbound = new ArrayList<>();
        EmbeddedChannel ch = newChannelWithTracker(tracker, outbound);
        try {
            ChannelHandlerContext ctx = ch.pipeline().lastContext();
            UUID world = UUID.randomUUID();
            UUID viewer = UUID.randomUUID();
            UUID near = UUID.randomUUID(); // 150 blocks -> Tier 1 (<= 200)
            UUID far = UUID.randomUUID();  // 260 blocks -> Tier 2 (> 200)
            grantProfile(tracker, near, far);

            var nearSnap = index.putSynthetic(near, world, 150, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            index.putSynthetic(far, world, 260, 64, 0, 0f, 0f, 0f, true, 1L, 1L, false);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 0, CFG);
            assertEquals(2, tracker.activeCount());
            outbound.clear();

            // 1. Main-hand swing on standing-still Tier-1 target -> emits Animate(SWING_MAIN_HAND)
            long now = System.nanoTime();
            index.recordSwing(near, false, now);
            index.recordSwing(near, false, now + 10_000_000L);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 5, CFG);
            assertEquals(1, outbound.size());
            assertEquals(0, FarPlayerPackets.outboundSelfSwingHand(outbound.getFirst(), nearSnap.replicaId()));
            outbound.clear();

            // 2. Next sync with no new swing -> 0 packets
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 10, CFG);
            assertTrue(outbound.isEmpty());

            // 3. Off-hand swing -> emits Animate(SWING_OFF_HAND)
            index.recordSwing(near, true, System.nanoTime());
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 15, CFG);
            assertEquals(1, outbound.size());
            assertEquals(1, FarPlayerPackets.outboundSelfSwingHand(outbound.getFirst(), nearSnap.replicaId()));
            outbound.clear();

            // 4. Stale swing (> 400ms old) on Tier-1 target -> 0 packets
            index.recordSwing(near, false, System.nanoTime() - 600_000_000L);
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 20, CFG);
            assertTrue(outbound.isEmpty(), "Expired swing must not be emitted");

            // 5. Fresh swing on Tier-2 (> 200 blocks) target -> 0 packets
            index.recordSwing(far, false, System.nanoTime());
            tracker.sync(ctx, index, viewer, world, 0, 0, 512, 30, CFG);
            assertTrue(outbound.isEmpty(), "Tier-2/3 far targets must skip swing animation");
        } finally {
            ch.finishAndReleaseAll();
        }
    }
}
