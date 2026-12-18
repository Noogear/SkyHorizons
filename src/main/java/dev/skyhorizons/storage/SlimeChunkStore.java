package dev.skyhorizons.storage;

import dev.skyhorizons.nms.ReflectionKit;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutput;
import java.io.DataOutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * AdvancedSlimePaper (ASP) read-only {@link ChunkStore} implementation binding modern
 * {@code net.kyori.adventure.nbt.BinaryTagIO} and ASP chunk accessors dynamically via cached {@link MethodHandle}s.
 */
public final class SlimeChunkStore implements ChunkStore {
    private static final String API = "com.infernalsuite.asp.api.";
    private static final String NBT = "net.kyori.adventure.nbt.";

    private final int minSectionY;
    private final int sectionCount;
    private final int version;
    private final Executor io;
    private final MethodHandle chunk;
    private final MethodHandle sections;
    private final MethodHandle entities;
    private final MethodHandle heightmaps;
    private final MethodHandle blocks;
    private final MethodHandle biomes;
    private final MethodHandle sky;
    private final MethodHandle block;
    private final MethodHandle nibbleBacking;
    private final MethodHandle write;

    public static SlimeChunkStore tryOpen(String worldName, int minSectionY, int sectionCount, Executor io) {
        try {
            Class<?> api = ReflectionKit.findClass(API + "AdvancedSlimePaperAPI");
            if (api == null) return null;
            Object instance = api.getMethod("instance").invoke(null);
            Object loaded = api.getMethod("getLoadedWorld", String.class).invoke(instance, worldName);
            if (loaded == null) return null;
            Object writer = Class.forName(NBT + "BinaryTagIO").getMethod("writer").invoke(null);
            MethodHandle writeTag = MethodHandles.publicLookup().unreflect(
                Class.forName(NBT + "BinaryTagIO$Writer").getMethod(
                    "write", Class.forName(NBT + "CompoundBinaryTag"), DataOutput.class))
                .bindTo(writer)
                .asType(MethodType.methodType(void.class, Object.class, DataOutput.class));
            int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
            return new SlimeChunkStore(loaded, Class.forName(API + "world.SlimeWorld"), writeTag,
                dataVersion, minSectionY, sectionCount, io);
        } catch (Error e) {
            throw e;
        } catch (Throwable ignored) {
            return null;
        }
    }

    SlimeChunkStore(
        Object world, Class<?> worldType, MethodHandle write,
        int version, int minSectionY, int sectionCount, Executor io
    ) throws ReflectiveOperationException {
        this.version = version;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
        this.io = io;
        this.write = write;
        var lookup = MethodHandles.publicLookup();
        var getter = worldType.getMethod("getChunk", int.class, int.class);
        this.chunk = lookup.unreflect(getter).bindTo(world)
            .asType(MethodType.methodType(Object.class, int.class, int.class));
        Class<?> column = getter.getReturnType();
        Class<?> section = column.getMethod("getSections").getReturnType().getComponentType();
        this.sections = accessor(column, "getSections", Object[].class);
        this.entities = accessor(column, "getTileEntities", Iterable.class);
        this.heightmaps = accessor(column, "getHeightMaps", Object.class);
        this.blocks = accessor(section, "getBlockStatesTag", Object.class);
        this.biomes = accessor(section, "getBiomeTag", Object.class);
        this.sky = accessor(section, "getSkyLight", Object.class);
        this.block = accessor(section, "getBlockLight", Object.class);
        this.nibbleBacking = accessor(section.getMethod("getSkyLight").getReturnType(), "getBacking", byte[].class);
    }

    private static MethodHandle accessor(Class<?> type, String name, Class<?> result) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().unreflect(type.getMethod(name))
            .asType(MethodType.methodType(result, Object.class));
    }

    @Override
    public Presence presence(int cx, int cz, long nowNs) {
        return Presence.PRESENT;
    }

    @Override
    public void observe(int cx, int cz, boolean exists, long nowNs) {}

    @Override
    public boolean isProbing(int cx, int cz) { return false; }

    @Override
    public CompletableFuture<Optional<CompoundTag>> readAsync(int cx, int cz) {
        return CompletableFuture.supplyAsync(() -> Optional.ofNullable(readSync(cx, cz)), io);
    }

    private CompoundTag readSync(int cx, int cz) {
        try {
            Object sc = chunk.invokeExact(cx, cz);
            if (sc == null) return null;
            CompoundTag out = new CompoundTag();
            out.putInt("DataVersion", version);
            out.putInt("xPos", cx);
            out.putInt("zPos", cz);
            out.putInt("yPos", minSectionY);
            out.putString("Status", "minecraft:full");
            out.putBoolean("isLightOn", true);

            putTag(out, "Heightmaps", heightmaps.invokeExact(sc));

            Object[] secs = (Object[]) sections.invokeExact(sc);
            ListTag secList = new ListTag();
            if (secs != null) {
                int limit = Math.min(secs.length, sectionCount);
                for (int i = 0; i < limit; i++) {
                    Object s = secs[i];
                    if (s == null) continue;
                    CompoundTag st = new CompoundTag();
                    st.putByte("Y", (byte) (minSectionY + i));
                    putTag(st, "block_states", blocks.invokeExact(s));
                    putTag(st, "biomes", biomes.invokeExact(s));
                    putLight(st, "SkyLight", sky.invokeExact(s));
                    putLight(st, "BlockLight", block.invokeExact(s));
                    secList.add(st);
                }
            }
            out.put("sections", secList);

            ListTag teList = new ListTag();
            Iterable<?> tes = (Iterable<?>) entities.invokeExact(sc);
            if (tes != null) {
                for (Object te : tes) {
                    if (te != null) teList.add(convert(te));
                }
            }
            out.put("block_entities", teList);
            return out;
        } catch (Error e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to decode Slime chunk (" + cx + ", " + cz + ")", t);
        }
    }

    private CompoundTag convert(Object adventureTag) throws Throwable {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        write.invokeExact(adventureTag, (DataOutput) new DataOutputStream(baos));
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }

    private void putTag(CompoundTag target, String key, Object adventureTag) throws Throwable {
        if (adventureTag != null) target.put(key, convert(adventureTag));
    }

    private void putLight(CompoundTag target, String key, Object nibble) throws Throwable {
        if (nibble == null) return;
        byte[] arr = (byte[]) nibbleBacking.invokeExact(nibble);
        if (arr != null && arr.length == 2048) target.putByteArray(key, arr.clone());
    }
}
