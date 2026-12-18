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
import java.io.DataOutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * AdvancedSlimePaper (ASP) read-only {@link ChunkStore} implementation using {@link ReflectionKit}.
 */
public final class SlimeChunkStore implements ChunkStore {
    private static final String API = "com.infernalsuite.asp.api.AdvancedSlimePaperAPI";
    private static final String NBT_STREAM = "com.flowpowered.nbt.stream.NBTOutputStream";
    private static final String TAG = "com.flowpowered.nbt.Tag";

    private final Object world;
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
    private final MethodHandle write;

    public static SlimeChunkStore tryOpen(String worldName, int minSectionY, int sectionCount, Executor io) {
        try {
            Class<?> api = ReflectionKit.findClass(API);
            if (api == null) return null;
            MethodHandle instMh = ReflectionKit.findStatic(api, MethodType.methodType(api), "instance");
            if (instMh == null) return null;
            Object instance = instMh.invoke();
            Class<?> worldType = ReflectionKit.findClass("com.infernalsuite.asp.api.world.SlimeWorld");
            if (worldType == null) return null;
            MethodHandle getWorld = ReflectionKit.findVirtual(api, MethodType.methodType(worldType, String.class), "getLoadedWorld");
            if (getWorld == null) return null;
            Object loaded = getWorld.invoke(instance, worldName);
            if (loaded == null) return null;
            Class<?> stream = ReflectionKit.findClass(NBT_STREAM);
            Class<?> tag = ReflectionKit.findClass(TAG);
            MethodHandle writeTag = ReflectionKit.findVirtual(stream, MethodType.methodType(void.class, tag), "writeTag");
            if (writeTag == null) return null;
            int dataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
            return new SlimeChunkStore(loaded, worldType, writeTag, dataVersion, minSectionY, sectionCount, io);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private SlimeChunkStore(
        Object world, Class<?> worldType, MethodHandle write, int version,
        int minSectionY, int sectionCount, Executor io
    ) throws ReflectiveOperationException {
        this.world = world;
        this.write = write;
        this.version = version;
        this.minSectionY = minSectionY;
        this.sectionCount = sectionCount;
        this.io = io;
        Class<?> chunkType = Class.forName("com.infernalsuite.asp.api.world.SlimeChunk");
        Class<?> sectionType = Class.forName("com.infernalsuite.asp.api.world.SlimeChunkSection");
        Class<?> compound = Class.forName("com.flowpowered.nbt.CompoundTag");
        Class<?> nibble = Class.forName("com.infernalsuite.asp.api.utils.NibbleArray");
        this.chunk = ReflectionKit.findVirtual(worldType, MethodType.methodType(chunkType, int.class, int.class), "getChunk");
        this.sections = ReflectionKit.findVirtual(chunkType, MethodType.methodType(sectionType.arrayType()), "getSections");
        this.entities = ReflectionKit.findVirtual(chunkType, MethodType.methodType(List.class), "getTileEntities");
        this.heightmaps = ReflectionKit.findVirtual(chunkType, MethodType.methodType(compound), "getHeightMaps");
        this.blocks = ReflectionKit.findVirtual(sectionType, MethodType.methodType(compound), "getBlockStatesTag");
        this.biomes = ReflectionKit.findVirtual(sectionType, MethodType.methodType(compound), "getBiomeTag");
        this.sky = ReflectionKit.findVirtual(sectionType, MethodType.methodType(nibble), "getSkyLight");
        this.block = ReflectionKit.findVirtual(sectionType, MethodType.methodType(nibble), "getBlockLight");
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
            Object sc = chunk.invoke(world, cx, cz);
            if (sc == null) return null;
            CompoundTag out = new CompoundTag();
            out.putInt("DataVersion", version);
            out.putInt("xPos", cx);
            out.putInt("zPos", cz);
            out.putInt("yPos", minSectionY);
            out.putString("Status", "minecraft:full");
            out.putBoolean("isLightOn", true);

            Object hm = heightmaps.invoke(sc);
            if (hm != null) out.put("Heightmaps", convert(hm));

            Object[] secs = (Object[]) sections.invoke(sc);
            ListTag secList = new ListTag();
            if (secs != null) {
                for (int i = 0; i < secs.length && i < sectionCount; i++) {
                    Object s = secs[i];
                    if (s == null) continue;
                    CompoundTag st = new CompoundTag();
                    st.putByte("Y", (byte) (minSectionY + i));
                    putTag(st, "block_states", blocks.invoke(s));
                    putTag(st, "biomes", biomes.invoke(s));
                    putLight(st, "SkyLight", sky.invoke(s));
                    putLight(st, "BlockLight", block.invoke(s));
                    secList.add(st);
                }
            }
            out.put("sections", secList);

            @SuppressWarnings("unchecked")
            List<Object> tes = (List<Object>) entities.invoke(sc);
            ListTag teList = new ListTag();
            if (tes != null) {
                for (Object te : tes) {
                    if (te != null) teList.add(convert(te));
                }
            }
            out.put("block_entities", teList);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private CompoundTag convert(Object flowTag) throws Throwable {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        Class<?> streamCls = ReflectionKit.findClass(NBT_STREAM);
        Object nbtOut = streamCls.getConstructor(java.io.OutputStream.class, boolean.class).newInstance(baos, false);
        write.invoke(nbtOut, flowTag);
        ((java.io.Closeable) nbtOut).close();
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            return NbtIo.read(dis, NbtAccounter.unlimitedHeap());
        }
    }

    private void putTag(CompoundTag target, String key, Object flowTag) throws Throwable {
        if (flowTag != null) target.put(key, convert(flowTag));
    }

    private void putLight(CompoundTag target, String key, Object nibble) throws Throwable {
        if (nibble == null) return;
        MethodHandle backing = ReflectionKit.findVirtual(nibble.getClass(), MethodType.methodType(byte[].class), "getBacking");
        if (backing != null) {
            byte[] arr = (byte[]) backing.invoke(nibble);
            if (arr != null && arr.length == 2048) target.putByteArray(key, arr);
        }
    }
}
