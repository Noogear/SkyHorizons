package dev.skyhorizons.storage;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import org.junit.jupiter.api.Test;

import java.io.DataOutput;
import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;

final class SlimeChunkStoreTest {
    private static final Executor DIRECT = Runnable::run;

    public static final class FakeCompoundBinaryTag {
        final CompoundTag payload;
        final boolean failWrite;

        FakeCompoundBinaryTag(CompoundTag payload, boolean failWrite) {
            this.payload = payload;
            this.failWrite = failWrite;
        }
    }

    public static final class FakeBinaryTagWriter {
        public void write(FakeCompoundBinaryTag tag, DataOutput out) throws IOException {
            if (tag.failWrite) throw new IOException("corrupt adventure nbt");
            NbtIo.write(tag.payload, out);
        }
    }

    public static final class FakeNibble {
        final byte[] backing;

        FakeNibble(byte[] backing) {
            this.backing = backing;
        }

        public byte[] getBacking() {
            return backing;
        }
    }

    public static final class FakeSection {
        final FakeCompoundBinaryTag blocks, biomes;
        final FakeNibble sky, block;

        FakeSection(FakeCompoundBinaryTag blocks, FakeCompoundBinaryTag biomes, FakeNibble sky, FakeNibble block) {
            this.blocks = blocks;
            this.biomes = biomes;
            this.sky = sky;
            this.block = block;
        }

        public FakeCompoundBinaryTag getBlockStatesTag() { return blocks; }
        public FakeCompoundBinaryTag getBiomeTag() { return biomes; }
        public FakeNibble getSkyLight() { return sky; }
        public FakeNibble getBlockLight() { return block; }
    }

    public static final class FakeChunk {
        final FakeSection[] sections;
        final Collection<FakeCompoundBinaryTag> tileEntities;
        final FakeCompoundBinaryTag heightMaps;

        FakeChunk(FakeSection[] sections, Collection<FakeCompoundBinaryTag> tileEntities, FakeCompoundBinaryTag heightMaps) {
            this.sections = sections;
            this.tileEntities = tileEntities;
            this.heightMaps = heightMaps;
        }

        public FakeSection[] getSections() { return sections; }
        public Collection<FakeCompoundBinaryTag> getTileEntities() { return tileEntities; }
        public FakeCompoundBinaryTag getHeightMaps() { return heightMaps; }
    }

    public static final class FakeWorld {
        final FakeChunk chunk;
        final Error errorToThrow;

        FakeWorld(FakeChunk chunk, Error errorToThrow) {
            this.chunk = chunk;
            this.errorToThrow = errorToThrow;
        }

        public FakeChunk getChunk(int cx, int cz) {
            if (errorToThrow != null) throw errorToThrow;
            return chunk;
        }
    }

    private static SlimeChunkStore newStore(FakeWorld world) throws Exception {
        FakeBinaryTagWriter writer = new FakeBinaryTagWriter();
        MethodHandle write = MethodHandles.publicLookup()
            .findVirtual(FakeBinaryTagWriter.class, "write",
                MethodType.methodType(void.class, FakeCompoundBinaryTag.class, DataOutput.class))
            .bindTo(writer)
            .asType(MethodType.methodType(void.class, Object.class, DataOutput.class));
        return new SlimeChunkStore(world, FakeWorld.class, write, 4500, -4, 4, DIRECT);
    }

    @Test
    void decodesChunkWithDynamicAdventureHandlesAndDefensiveLightCopy() throws Exception {
        byte[] liveSky = new byte[2048];
        Arrays.fill(liveSky, (byte) 0xAB);
        byte[] liveBlock = new byte[2048];
        Arrays.fill(liveBlock, (byte) 0x34);

        CompoundTag bs = new CompoundTag();
        bs.putString("k", "blocks");
        CompoundTag bi = new CompoundTag();
        bi.putString("k", "biomes");
        CompoundTag hm = new CompoundTag();
        hm.putLongArray("WORLD_SURFACE", new long[]{1L, 2L});
        CompoundTag te = new CompoundTag();
        te.putString("id", "minecraft:chest");

        FakeSection sec = new FakeSection(new FakeCompoundBinaryTag(bs, false), new FakeCompoundBinaryTag(bi, false),
            new FakeNibble(liveSky), new FakeNibble(liveBlock));
        FakeWorld world = new FakeWorld(
            new FakeChunk(new FakeSection[]{sec}, List.of(new FakeCompoundBinaryTag(te, false)), new FakeCompoundBinaryTag(hm, false)),
            null
        );

        SlimeChunkStore store = newStore(world);
        Optional<CompoundTag> result = store.readAsync(3, -5).join();
        assertTrue(result.isPresent());
        CompoundTag tag = result.get();
        assertEquals(3, tag.getIntOr("xPos", 0));
        assertEquals(-5, tag.getIntOr("zPos", 0));
        assertTrue(tag.getCompound("Heightmaps").isPresent());
        ListTag sections = tag.getListOrEmpty("sections");
        assertEquals(1, sections.size());
        CompoundTag st = sections.getCompound(0).orElseThrow();
        assertEquals((byte) -4, st.getByteOr("Y", (byte) 0));

        // Mutating ASP's live nibble arrays must NOT mutate the decoded CompoundTag.
        Arrays.fill(liveSky, (byte) 0x00);
        Arrays.fill(liveBlock, (byte) 0x00);
        assertEquals((byte) 0xAB, st.getByteArray("SkyLight").orElseThrow()[0]);
        assertEquals((byte) 0x34, st.getByteArray("BlockLight").orElseThrow()[0]);
        assertEquals(1, tag.getListOrEmpty("block_entities").size());
    }

    @Test
    void propagatesErrorsAndDecodeFailuresInsteadOfSwallowing() throws Exception {
        SlimeChunkStore errorStore = newStore(new FakeWorld(null, new AssertionError("fatal jvm error")));
        CompletionException errEx = assertThrows(CompletionException.class, () -> errorStore.readAsync(0, 0).join());
        assertInstanceOf(AssertionError.class, errEx.getCause());

        FakeSection badSec = new FakeSection(new FakeCompoundBinaryTag(new CompoundTag(), true), null, null, null);
        SlimeChunkStore decodeFailStore = newStore(new FakeWorld(new FakeChunk(new FakeSection[]{badSec}, List.of(), null), null));
        CompletionException decEx = assertThrows(CompletionException.class, () -> decodeFailStore.readAsync(1, 2).join());
        assertInstanceOf(IllegalStateException.class, decEx.getCause());
    }
}
