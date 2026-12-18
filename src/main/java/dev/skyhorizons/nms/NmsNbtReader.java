package dev.skyhorizons.nms;

import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.mojang.serialization.Codec;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Zero-Codec fast NBT reader for Anvil/Slime chunk tags, isolated cleanly in L1 {@code nms}.
 */
public final class NmsNbtReader {
    public enum DiskLightStatus { OK, NEEDS_RELIGHT, UNUSABLE }

    public static final Heightmap.Types[] KEPT_HEIGHTMAPS = {
        Heightmap.Types.WORLD_SURFACE,
        Heightmap.Types.MOTION_BLOCKING
    };

    private static final int MAX_SIMPLE_BLOCK_STATES = 4096;
    private static final ConcurrentHashMap<String, BlockState> SIMPLE_BLOCK_STATES = new ConcurrentHashMap<>(512);

    public static void clearCaches() { SIMPLE_BLOCK_STATES.clear(); }

    private NmsNbtReader() {}

    public static boolean hasMatchingCoords(CompoundTag tag, int x, int z) {
        return tag != null
            && tag.getIntOr(SerializableChunkData.X_POS_TAG, Integer.MIN_VALUE) == x
            && tag.getIntOr(SerializableChunkData.Z_POS_TAG, Integer.MIN_VALUE) == z;
    }

    public static DiskLightStatus classifyDiskLight(CompoundTag tag, int runtimeVersion) {
        if (tag == null) return DiskLightStatus.UNUSABLE;
        boolean biomeRetrogen = isBiomeOnlyRetrogen(tag);
        ChunkStatus status = SerializableChunkData.getChunkStatusFromTag(tag);
        if (status == null || (!biomeRetrogen && !status.isOrAfter(ChunkStatus.LIGHT))) {
            return DiskLightStatus.UNUSABLE;
        }
        boolean fullChunk = biomeRetrogen || status == ChunkStatus.FULL;
        if (hasValidDiskLight(tag, runtimeVersion, fullChunk)) return DiskLightStatus.OK;
        return fullChunk ? DiskLightStatus.NEEDS_RELIGHT : DiskLightStatus.UNUSABLE;
    }

    /** Accepts matching Starlight version or Paper v10 full chunks on Leaf v11, requiring a valid ByteTag isLightOn. */
    public static boolean hasValidDiskLight(CompoundTag tag, int runtimeVersion, boolean fullChunk) {
        if (tag.contains(SaveUtil.STARLIGHT_VERSION_TAG)) {
            int saved = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
            boolean compatible = saved == runtimeVersion || (saved == 10 && runtimeVersion == 11 && fullChunk);
            return compatible && tag.get(SerializableChunkData.IS_LIGHT_ON_TAG) instanceof ByteTag;
        }
        return tag.getBooleanOr(SerializableChunkData.IS_LIGHT_ON_TAG, false);
    }

    /** MC 26.4 biome-only retrogen of previously FULL terrain (status=minecraft:noise_biomes, target=minecraft:full). */
    public static boolean isBiomeOnlyRetrogen(CompoundTag tag) {
        String status = tag.getStringOr("status", "");
        if (!status.equals("minecraft:noise_biomes") && !status.equals("noise_biomes")) return false;
        if (!(tag.get("retrogen") instanceof CompoundTag retrogen)) return false;
        if (retrogen.getBooleanOr("has_below_zero_retrogen", false)) return false;
        String target = retrogen.getStringOr("target_status", "");
        if (!target.equals("minecraft:full") && !target.equals("full")) return false;
        ListTag rerun = retrogen.getListOrEmpty("statuses_to_rerun");
        if (rerun.size() != 1) return false;
        String only = rerun.getStringOr(0, "");
        return only.equals("minecraft:biomes") || only.equals("biomes");
    }

    public static boolean extractSections(
        CompoundTag tag,
        LevelChunkSection[] outSections,
        DataLayer[] outSky,
        DataLayer[] outBlock,
        boolean starlight,
        int minSectionY,
        int sectionCount,
        boolean hasSky,
        PalettedContainerFactory factory,
        Codec<PalettedContainer<BlockState>> blockStatesCodec,
        Codec<PalettedContainer<Holder<Biome>>> biomesCodec,
        Registry<Biome> biomeRegistry,
        ConcurrentHashMap<String, Holder<Biome>> biomeCache
    ) {
        ListTag sectionTags = tag.getListOrEmpty(SerializableChunkData.SECTIONS_TAG);
        boolean nonEmpty = false;
        for (int idx = 0, len = sectionTags.size(); idx < len; idx++) {
            var opt = sectionTags.getCompound(idx);
            if (opt.isEmpty()) continue;
            CompoundTag sectionTag = opt.get();
            byte sectionY = sectionTag.getByteOr("Y", Byte.MIN_VALUE);
            if (sectionY == Byte.MIN_VALUE && !sectionTag.contains("Y")) continue;
            int i = sectionY - minSectionY;
            if (i >= 0 && i < sectionCount) {
                PalettedContainer<BlockState> blocks = sectionTag.get("block_states") instanceof CompoundTag blocksTag
                    ? parseBlockStatesFast(blocksTag, factory, blockStatesCodec)
                    : factory.createForBlockStates();
                PalettedContainer<Holder<Biome>> biomes = sectionTag.get("biomes") instanceof CompoundTag biomesTag
                    ? (biomeRegistry != null
                        ? parseBiomesFast(biomesTag, factory, biomeRegistry, biomeCache, biomesCodec)
                        : biomesCodec.parse(NbtOps.INSTANCE, biomesTag).getOrThrow())
                    : factory.createForBiomes();
                LevelChunkSection section = new LevelChunkSection(blocks, biomes);
                outSections[i] = section;
                if (!section.hasOnlyAir()) nonEmpty = true;
            }
            if (i < -1 || i > sectionCount) continue;
            DataLayer blockData = sectionTag.get(SerializableChunkData.BLOCK_LIGHT_TAG) instanceof ByteArrayTag bt
                ? new DataLayer(bt.getAsByteArray()) : null;
            DataLayer skyData = hasSky && sectionTag.get(SerializableChunkData.SKY_LIGHT_TAG) instanceof ByteArrayTag st
                ? new DataLayer(st.getAsByteArray()) : null;
            if (starlight) {
                if (hasSky) outSky[i + 1] = NmsBridge.INSTANCE.toVanillaNibble(skyData, sectionTag.getIntOr(SaveUtil.SKYLIGHT_STATE_TAG, -1));
                outBlock[i + 1] = NmsBridge.INSTANCE.toVanillaNibble(blockData, sectionTag.getIntOr(SaveUtil.BLOCKLIGHT_STATE_TAG, -1));
            } else {
                if (hasSky) outSky[i + 1] = skyData;
                outBlock[i + 1] = blockData;
            }
        }
        return nonEmpty;
    }

    public static void extractHeightmaps(CompoundTag tag, Map<Heightmap.Types, long[]> out) {
        CompoundTag heightmaps = tag.getCompoundOrEmpty(SerializableChunkData.HEIGHTMAPS_TAG);
        if (heightmaps.isEmpty()) return;
        for (Heightmap.Types type : KEPT_HEIGHTMAPS) {
            if (heightmaps.get(type.getSerializationKey()) instanceof LongArrayTag arr) {
                out.put(type, arr.getAsLongArray());
            }
        }
    }

    public static PalettedContainer<BlockState> parseBlockStatesFast(
        CompoundTag blocksTag, PalettedContainerFactory factory, Codec<PalettedContainer<BlockState>> fallbackCodec
    ) {
        if (blocksTag.get("palette") instanceof ListTag paletteTag) {
            int size = paletteTag.size();
            if (size == 1 && !blocksTag.contains("data")) {
                BlockState state = parseBlockStateEntry(paletteTag.get(0));
                if (state != null) return new PalettedContainer<>(state, factory.blockStatesStrategy());
            } else if (size > 1 && blocksTag.get("data") instanceof LongArrayTag dataTag) {
                List<BlockState> entries = new ArrayList<>(size);
                boolean ok = true;
                for (int i = 0; i < size; i++) {
                    BlockState state = parseBlockStateEntry(paletteTag.get(i));
                    if (state == null) { ok = false; break; }
                    entries.add(state);
                }
                if (ok) {
                    var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
                    var result = PalettedContainer.unpack(factory.blockStatesStrategy(), packed, factory.defaultBlockState(), null);
                    if (result.isSuccess()) return result.getOrThrow();
                }
            }
        }
        return fallbackCodec.parse(NbtOps.INSTANCE, blocksTag).getOrThrow();
    }

    private static BlockState parseBlockStateEntry(Tag rawEntry) {
        if (rawEntry instanceof StringTag st) return resolveSimpleBlockState(st.value());
        if (!(rawEntry instanceof CompoundTag entry)) return null;
        String name = entry.getStringOr("id", "");
        Tag propsTag;
        if (!name.isEmpty()) {
            propsTag = entry.get("properties");
        } else {
            name = entry.getStringOr("Name", "");
            if (name.isEmpty()) return null;
            propsTag = entry.get("Properties");
        }
        BlockState state = resolveSimpleBlockState(name);
        if (state == null) return null;
        if (propsTag == null) return state;
        if (!(propsTag instanceof CompoundTag props)) return null;
        if (props.isEmpty()) return state;
        StateDefinition<Block, BlockState> def = state.getBlock().getStateDefinition();
        for (String key : props.keySet()) {
            Property<?> prop = def.getProperty(key);
            if (prop == null) return null;
            String val = props.getStringOr(key, null);
            if (val == null) return null;
            state = applyProperty(state, prop, val);
            if (state == null) return null;
        }
        return state;
    }

    private static BlockState resolveSimpleBlockState(String name) {
        BlockState cached = SIMPLE_BLOCK_STATES.get(name);
        if (cached != null) return cached;
        Identifier id = Identifier.tryParse(name);
        if (id == null) return null;
        var opt = BuiltInRegistries.BLOCK.getOptional(id);
        if (opt.isEmpty()) return null;
        BlockState state = opt.get().defaultBlockState();
        if (SIMPLE_BLOCK_STATES.size() < MAX_SIMPLE_BLOCK_STATES) SIMPLE_BLOCK_STATES.put(name, state);
        return state;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static BlockState applyProperty(BlockState state, Property prop, String rawValue) {
        var parsed = prop.getValue(rawValue);
        return parsed.isPresent() ? state.setValue(prop, (Comparable) parsed.get()) : null;
    }

    public static PalettedContainer<Holder<Biome>> parseBiomesFast(
        CompoundTag biomesTag, PalettedContainerFactory factory,
        Registry<Biome> biomeRegistry, ConcurrentHashMap<String, Holder<Biome>> cache,
        Codec<PalettedContainer<Holder<Biome>>> fallbackCodec
    ) {
        if (biomesTag.get("palette") instanceof ListTag paletteTag) {
            int size = paletteTag.size();
            if (size == 1 && !biomesTag.contains("data")) {
                Holder<Biome> holder = paletteTag.get(0) instanceof StringTag st ? resolveBiomeHolder(st.value(), biomeRegistry, cache) : null;
                if (holder != null) return new PalettedContainer<>(holder, factory.biomeStrategy());
            } else if (size > 1 && biomesTag.get("data") instanceof LongArrayTag dataTag) {
                List<Holder<Biome>> entries = new ArrayList<>(size);
                boolean ok = true;
                for (int i = 0; i < size; i++) {
                    Holder<Biome> holder = paletteTag.get(i) instanceof StringTag st ? resolveBiomeHolder(st.value(), biomeRegistry, cache) : null;
                    if (holder == null) { ok = false; break; }
                    entries.add(holder);
                }
                if (ok) {
                    var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
                    var result = PalettedContainer.unpack(factory.biomeStrategy(), packed, factory.defaultBiome(), null);
                    if (result.isSuccess()) return result.getOrThrow();
                }
            }
        }
        return fallbackCodec.parse(NbtOps.INSTANCE, biomesTag).getOrThrow();
    }

    private static Holder<Biome> resolveBiomeHolder(
        String name, Registry<Biome> biomeRegistry, ConcurrentHashMap<String, Holder<Biome>> cache
    ) {
        if (name.isEmpty()) return null;
        Holder<Biome> cached = cache != null ? cache.get(name) : null;
        if (cached != null) return cached;
        Identifier id = Identifier.tryParse(name);
        if (id == null) return null;
        var opt = biomeRegistry.get(ResourceKey.create(Registries.BIOME, id));
        if (opt.isEmpty()) return null;
        Holder<Biome> holder = opt.get();
        if (cache != null) cache.put(name, holder);
        return holder;
    }
}
