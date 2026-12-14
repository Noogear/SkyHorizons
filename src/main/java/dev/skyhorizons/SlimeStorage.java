package dev.skyhorizons;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;

import java.io.*;
import java.lang.reflect.Method;

final class SlimeStorage {
    private static final String API = "com.infernalsuite.asp.api.";
    private final Object world, writer;
    private final Method chunk, write;
    private final Class<?> column, section;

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
        this.world = world;
        chunk = Class.forName(API + "world.SlimeWorld").getMethod("getChunk", int.class, int.class);
        column = chunk.getReturnType();
        section = column.getMethod("getSections").getReturnType().getComponentType();
        String nbt = "net.kyori.adventure.nbt.";
        writer = Class.forName(nbt + "BinaryTagIO").getMethod("writer").invoke(null);
        write = Class.forName(nbt + "BinaryTagIO$Writer").getMethod("write",
            Class.forName(nbt + "CompoundBinaryTag"), DataOutput.class);
    }

    private CompoundTag convert(Object value) throws ReflectiveOperationException, IOException {
        var output = new ByteArrayOutputStream();
        write.invoke(writer, value, new DataOutputStream(output));
        return NbtIo.read(new DataInputStream(new ByteArrayInputStream(output.toByteArray())));
    }

    CompoundTag read(int x, int z, int min, int count) {
        try {
            var source = chunk.invoke(world, x, z);
            if (source == null) return null;
            var parts = (Object[]) column.getMethod("getSections").invoke(source);
            if (parts.length != count) throw new IOException("Unexpected Slime section range");
            var tag = new CompoundTag();
            tag.putInt("xPos", x);
            tag.putInt("zPos", z);
            tag.putInt("yPos", min);
            tag.putString("Status", "minecraft:full");
            tag.putInt("DataVersion", SharedConstants.getCurrentVersion().dataVersion().version());
            tag.putBoolean("isLightOn", true);
            var sections = new ListTag();
            for (int i = 0; i < parts.length; i++) {
                var part = parts[i];
                if (part == null) continue;
                var item = new CompoundTag();
                item.putByte("Y", (byte) (min + i));
                item.put("block_states", convert(section.getMethod("getBlockStatesTag").invoke(part)));
                item.put("biomes", convert(section.getMethod("getBiomeTag").invoke(part)));
                for (String name : new String[]{"SkyLight", "BlockLight"}) {
                    var light = section.getMethod("get" + name).invoke(part);
                    if (light != null) item.putByteArray(name, ((byte[]) light.getClass().getMethod("getBacking").invoke(light)).clone());
                }
                sections.add(item);
            }
            tag.put("sections", sections);
            var entities = new ListTag();
            for (var entity : (Iterable<?>) column.getMethod("getTileEntities").invoke(source)) entities.add(convert(entity));
            tag.put("block_entities", entities);
            tag.put("Heightmaps", convert(column.getMethod("getHeightMaps").invoke(source)));
            return tag;
        } catch (ReflectiveOperationException | IOException e) {
            throw new IllegalStateException("Cannot decode Slime chunk", e);
        }
    }
}
