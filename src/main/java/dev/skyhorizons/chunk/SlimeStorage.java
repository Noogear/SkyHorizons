package dev.skyhorizons.chunk;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

import java.io.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

public final class SlimeStorage {
    private static final String API = "com.infernalsuite.asp.api.";
    private final MethodHandle chunk, write, sections, heightMaps, entities;
    private final MethodHandle states, biomes, sky, block, backing;
    private final int version;

    static SlimeStorage find(String name) throws ReflectiveOperationException {
        Class<?> api;
        try {
            api = Class.forName(API + "AdvancedSlimePaperAPI");
        } catch (ClassNotFoundException absent) {
            return null;
        }
        Object world = api.getMethod("getLoadedWorld", String.class).invoke(api.getMethod("instance").invoke(null), name);
        if (world == null) return null;
        String nbt = "net.kyori.adventure.nbt.";
        var writer = Class.forName(nbt + "BinaryTagIO").getMethod("writer").invoke(null);
        var write = MethodHandles.publicLookup().unreflect(Class.forName(nbt + "BinaryTagIO$Writer").getMethod("write",
            Class.forName(nbt + "CompoundBinaryTag"), DataOutput.class)).bindTo(writer)
            .asType(MethodType.methodType(void.class, Object.class, DataOutput.class));
        return new SlimeStorage(world, Class.forName(API + "world.SlimeWorld"), write,
            SharedConstants.getCurrentVersion().dataVersion().version());
    }

    SlimeStorage(Object world, Class<?> worldType, MethodHandle write, int version) throws ReflectiveOperationException {
        this.version = version;
        this.write = write;
        var lookup = MethodHandles.publicLookup();
        var getter = worldType.getMethod("getChunk", int.class, int.class);
        chunk = lookup.unreflect(getter).bindTo(world).asType(MethodType.methodType(Object.class, int.class, int.class));
        var column = getter.getReturnType();
        var section = column.getMethod("getSections").getReturnType().getComponentType();
        sections = accessor(column, "getSections", Object[].class);
        entities = accessor(column, "getTileEntities", Iterable.class);
        heightMaps = accessor(column, "getHeightMaps", Object.class);
        states = accessor(section, "getBlockStatesTag", Object.class);
        biomes = accessor(section, "getBiomeTag", Object.class);
        sky = accessor(section, "getSkyLight", Object.class);
        block = accessor(section, "getBlockLight", Object.class);
        backing = accessor(section.getMethod("getSkyLight").getReturnType(), "getBacking", byte[].class);
    }

    private static MethodHandle accessor(Class<?> type, String name, Class<?> result) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().unreflect(type.getMethod(name))
            .asType(MethodType.methodType(result, Object.class));
    }

    private CompoundTag convert(Object value) throws Throwable {
        var output = new ByteArrayOutputStream();
        write.invokeExact(value, (DataOutput) new DataOutputStream(output));
        return NbtIo.read(new DataInputStream(new ByteArrayInputStream(output.toByteArray())));
    }

    private void putTag(CompoundTag target, String key, Object value) throws Throwable {
        if (value != null) target.put(key, convert(value));
    }

    private void putLight(CompoundTag target, String key, Object light) throws Throwable {
        if (light == null) return;
        var bytes = (byte[]) backing.invokeExact(light);
        if (bytes != null && bytes.length == 2048) target.putByteArray(key, bytes.clone());
    }

    CompoundTag read(int x, int z, int min, int count) {
        try {
            Object source = chunk.invokeExact(x, z);
            if (source == null) return null;
            var parts = (Object[]) sections.invokeExact(source);
            int limit = parts == null ? 0 : Math.min(parts.length, count);
            var tag = new CompoundTag();
            tag.putInt("xPos", x);
            tag.putInt("zPos", z);
            tag.putInt("yPos", min);
            tag.putString("Status", "minecraft:full");
            tag.putInt("DataVersion", version);
            tag.putBoolean("isLightOn", true);
            var sections = new ListTag();
            for (int i = 0; i < limit; i++) {
                var part = parts[i];
                if (part == null) continue;
                var item = new CompoundTag();
                item.putByte("Y", (byte) (min + i));
                putTag(item, "block_states", states.invokeExact(part));
                putTag(item, "biomes", biomes.invokeExact(part));
                putLight(item, "SkyLight", sky.invokeExact(part));
                putLight(item, "BlockLight", block.invokeExact(part));
                sections.add(item);
            }
            tag.put("sections", sections);
            var tags = new ListTag();
            var tiles = (Iterable<?>) entities.invokeExact(source);
            if (tiles != null) for (var entity : tiles) if (entity != null) tags.add(convert(entity));
            tag.put("block_entities", tags);
            putTag(tag, "Heightmaps", heightMaps.invokeExact(source));
            return tag;
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot decode Slime chunk", e);
        }
    }
}
