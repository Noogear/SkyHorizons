package dev.skyhorizons.nms;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Single base class unifying all 6 {@link StructureManager} overloads across MC 26.1.x and 26.3+.
 * Replaces duplicated {@code NoOpStructureManager} and {@code MemoryStructureManager}.
 */
public abstract class AbstractStructureManager extends StructureManager {
    protected AbstractStructureManager(ServerLevel level, boolean generateStructures) {
        super(level, new WorldOptions(level.getSeed(), generateStructures, false), null);
    }

    protected abstract List<StructureStart> allStarts();

    @Override
    public boolean shouldGenerateStructures() {
        return !allStarts().isEmpty();
    }

    private List<StructureStart> filter(Predicate<Structure> predicate) {
        List<StructureStart> src = allStarts();
        if (src.isEmpty()) return List.of();
        List<StructureStart> out = null;
        for (int i = 0, n = src.size(); i < n; i++) {
            StructureStart s = src.get(i);
            if (predicate.test(s.getStructure())) {
                if (out == null) out = new ArrayList<>(2);
                out.add(s);
            }
        }
        return out == null ? List.of() : out;
    }

    private List<StructureStart> filterExact(Structure structure) {
        List<StructureStart> src = allStarts();
        if (src.isEmpty()) return List.of();
        List<StructureStart> out = null;
        for (int i = 0, n = src.size(); i < n; i++) {
            StructureStart s = src.get(i);
            if (s.getStructure() == structure) {
                if (out == null) out = new ArrayList<>(2);
                out.add(s);
            }
        }
        return out == null ? List.of() : out;
    }

    public List<StructureStart> startsForStructure(ChunkPos pos, Predicate<Structure> predicate) {
        return filter(predicate);
    }

    public List<StructureStart> startsForStructure(SectionPos sectionPos, Structure structure) {
        return filterExact(structure);
    }

    public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate) {
        return filter(predicate);
    }

    public List<StructureStart> startsForStructure(int cx, int cz, Predicate<Structure> predicate, LevelAccessor level) {
        return filter(predicate);
    }

    public List<StructureStart> startsForStructure(int cx, int cz, Structure structure) {
        return filterExact(structure);
    }

    public boolean hasAnyStructureAt(BlockPos pos) {
        List<StructureStart> src = allStarts();
        for (int i = 0, n = src.size(); i < n; i++) {
            if (src.get(i).getBoundingBox().isInside(pos)) return true;
        }
        return false;
    }

    public static StructureManager noOp(ServerLevel level) {
        return new AbstractStructureManager(level, false) {
            @Override
            protected List<StructureStart> allStarts() {
                return List.of();
            }
        };
    }

    public static StructureManager of(ServerLevel level, List<StructureStart> starts) {
        if (starts == null || starts.isEmpty()) return noOp(level);
        return new AbstractStructureManager(level, true) {
            @Override
            protected List<StructureStart> allStarts() {
                return starts;
            }
        };
    }
}
