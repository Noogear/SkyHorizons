package dev.skyhorizons.chunk;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LightRecoveryTest {
    private static final int RUNTIME_LIGHT_VER = 10;

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void fullChunkWithValidLightIsOk() {
        var tag = new CompoundTag();
        tag.putString("Status", "minecraft:full");
        tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, RUNTIME_LIGHT_VER);
        tag.put(SerializableChunkData.IS_LIGHT_ON_TAG, ByteTag.valueOf(true));
        assertEquals(SkyChunkEncoder.DiskStatus.OK, SkyChunkEncoder.classifyDiskLight(tag, RUNTIME_LIGHT_VER));
    }

    @Test
    void fullChunkMissingLightTriggersNeedsLight() {
        var tag = new CompoundTag();
        tag.putString("Status", "minecraft:full");
        assertEquals(SkyChunkEncoder.DiskStatus.NEEDS_LIGHT, SkyChunkEncoder.classifyDiskLight(tag, RUNTIME_LIGHT_VER));
    }

    @Test
    void fullChunkWithOutdatedStarlightVersionTriggersNeedsLight() {
        var tag = new CompoundTag();
        tag.putString("Status", "minecraft:full");
        tag.putInt(SaveUtil.STARLIGHT_VERSION_TAG, RUNTIME_LIGHT_VER - 2);
        tag.put(SerializableChunkData.IS_LIGHT_ON_TAG, ByteTag.valueOf(true));
        assertEquals(SkyChunkEncoder.DiskStatus.NEEDS_LIGHT, SkyChunkEncoder.classifyDiskLight(tag, RUNTIME_LIGHT_VER));
    }

    @Test
    void biomeRetrogenMissingLightTriggersNeedsLight() {
        var tag = new CompoundTag();
        tag.putString("status", "minecraft:noise_biomes");
        var retrogen = new CompoundTag();
        retrogen.putBoolean("has_below_zero_retrogen", false);
        retrogen.putString("target_status", "minecraft:full");
        var rerun = new ListTag();
        rerun.add(StringTag.valueOf("minecraft:biomes"));
        retrogen.put("statuses_to_rerun", rerun);
        tag.put("retrogen", retrogen);
        assertEquals(SkyChunkEncoder.DiskStatus.NEEDS_LIGHT, SkyChunkEncoder.classifyDiskLight(tag, RUNTIME_LIGHT_VER));
    }

    @Test
    void nonFullChunkNeverTriggersNeedsLight() {
        for (String status : new String[]{"minecraft:empty", "minecraft:carvers", "minecraft:features", "minecraft:light"}) {
            var tag = new CompoundTag();
            tag.putString("Status", status);
            assertEquals(SkyChunkEncoder.DiskStatus.UNAVAILABLE, SkyChunkEncoder.classifyDiskLight(tag, RUNTIME_LIGHT_VER),
                "Status " + status + " must not trigger relight");
        }
    }
}
