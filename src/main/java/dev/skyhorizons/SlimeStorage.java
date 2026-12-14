package dev.skyhorizons;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

import java.io.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

final class SlimeStorage {
    private static final String API = "com.infernalsuite.asp.api.";
    private final MethodHandle chunk, write, sections, heightMaps, entities;
    private final MethodHandle states, biomes, sky, block, backing;
    private final int version = SharedConstants.getCurrentVersion().dataVersion().version();

    static SlimeStorage find(String name) throws ReflectiveOperationException {
        Class<?> api;
        try {
            api = Class.forName(API + "AdvancedSlimePaperAPI");
        } catch (ClassNotFoundException absent) {
            return null;
        }
        Object world = api.getMethod("getLoadedWorld", String.class).invoke(api.getMethod("instance").invoke(null), name);
        return world == null ? null : new SlimeStorage(world);
    }

    private SlimeStorage(Object world) throws ReflectiveOperationException {
        var lookup = MethodHandles.publicLookup();
        var getter = Class.forName(API + "world.SlimeWorld").getMethod("getChunk", int.class, int.class);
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
        String nbt = "net.kyori.adventure.nbt.";
        var writer = Class.forName(nbt + "BinaryTagIO").getMethod("writer").invoke(null);
        write = lookup.unreflect(Class.forName(nbt + "BinaryTagIO$Writer").getMethod("write",
            Class.forName(nbt + "CompoundBinaryTag"), DataOutput.class)).bindTo(writer)
            .asType(MethodType.methodType(void.class, Object.class, DataOutput.class));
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

    CompoundTag read(int x, int z, int min, int count) {
        try {
            Object source = chunk.invokeExact(x, z);
            if (source == null) return null;
            var parts = (Object[]) sections.invokeExact(source);
            if (parts.length != count) throw new IOException("Unexpected Slime section range");
            var tag = new CompoundTag();
            tag.putInt("xPos", x);
            tag.putInt("zPos", z);
            tag.putInt("yPos", min);
            tag.putString("Status", "minecraft:full");
            tag.putInt("DataVersion", version);
            tag.putBoolean("isLightOn", true);
            var sections = new ListTag();
            for (int i = 0; i < parts.length; i++) {
                var part = parts[i];
                if (part == null) continue;
                var item = new CompoundTag();
                item.putByte("Y", (byte) (min + i));
                item.put("block_states", convert(states.invokeExact(part)));
                item.put("biomes", convert(biomes.invokeExact(part)));
                Object skyLight = sky.invokeExact(part);
                Object blockLight = block.invokeExact(part);
                if (skyLight != null) item.putByteArray("SkyLight", ((byte[]) backing.invokeExact(skyLight)).clone());
                if (blockLight != null) item.putByteArray("BlockLight", ((byte[]) backing.invokeExact(blockLight)).clone());
                sections.add(item);
            }
            tag.put("sections", sections);
            var tags = new ListTag();
            for (var entity : (Iterable<?>) entities.invokeExact(source)) tags.add(convert(entity));
            tag.put("block_entities", tags);
            tag.put("Heightmaps", convert(heightMaps.invokeExact(source)));
            return tag;
        } catch (Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException("Cannot decode Slime chunk", e);
        }
    }
}
