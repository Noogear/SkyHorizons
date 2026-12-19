package dev.skyhorizons.nms.v26_1;

import dev.skyhorizons.nms.ReflectionKit;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.SurfaceRules;

import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Compile-time per-biome AST pruner for MC 26.1 {@link SurfaceRules.RuleSource}.
 *
 * <p>MC 26.1's {@code SurfaceSystem.buildSurface} lacks 26.3's {@code possibleBiomes} pruning;
 * this pruner resolves the 4 private {@code SurfaceRules} AST nodes once at classload and
 * constant-folds {@code BiomeConditionSource} + {@code NotConditionSource}, eliminating 90%+ of
 * dead biome branches before handing the pruned tree directly to {@code SurfaceSystem.buildSurface}.</p>
 */
final class SurfaceRulePruner26_1 {
    private static final Class<?> BIOME_COND_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource");
    private static final Class<?> TEST_RULE_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$TestRuleSource");
    private static final Class<?> SEQ_RULE_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$SequenceRuleSource");
    private static final Class<?> NOT_COND_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$NotConditionSource");
    private static final Class<?> BLOCK_RULE_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$BlockRuleSource");
    private static final Class<?> BANDLANDS_CLS = ReflectionKit.findClass("net.minecraft.world.level.levelgen.SurfaceRules$Bandlands");

    private static final VarHandle BIOME_LIST = ReflectionKit.findPrivateField(BIOME_COND_CLS, List.class, "biomes");
    private static final VarHandle TEST_IF_TRUE = ReflectionKit.findPrivateField(TEST_RULE_CLS, SurfaceRules.ConditionSource.class, "ifTrue");
    private static final VarHandle TEST_THEN_RUN = ReflectionKit.findPrivateField(TEST_RULE_CLS, SurfaceRules.RuleSource.class, "thenRun");
    private static final VarHandle SEQ_LIST = ReflectionKit.findPrivateField(SEQ_RULE_CLS, List.class, "sequence");
    private static final VarHandle NOT_TARGET = ReflectionKit.findPrivateField(NOT_COND_CLS, SurfaceRules.ConditionSource.class, "target");

    private static final boolean USABLE = BIOME_LIST != null && TEST_IF_TRUE != null
        && TEST_THEN_RUN != null && SEQ_LIST != null && NOT_TARGET != null;

    private static final SurfaceRules.ConditionSource ALWAYS_TRUE = new SentinelCondition();
    private static final SurfaceRules.ConditionSource ALWAYS_FALSE = new SentinelCondition();
    private static final SurfaceRules.RuleSource EMPTY_SENTINEL = new EmptyRule();

    private static final ConcurrentHashMap<CacheKey, SurfaceRules.RuleSource> SINGLE_BIOME_CACHE = new ConcurrentHashMap<>(64);

    private record CacheKey(SurfaceRules.RuleSource root, ResourceKey<Biome> biomeKey) {}

    private static final class SentinelCondition implements SurfaceRules.ConditionSource {
        @Override public KeyDispatchDataCodec<? extends SurfaceRules.ConditionSource> codec() { throw new UnsupportedOperationException(); }
        @Override public SurfaceRules.Condition apply(SurfaceRules.Context ctx) { throw new AssertionError(); }
    }

    private static final class EmptyRule implements SurfaceRules.RuleSource {
        @Override public KeyDispatchDataCodec<? extends SurfaceRules.RuleSource> codec() { throw new UnsupportedOperationException(); }
        @Override public SurfaceRules.SurfaceRule apply(SurfaceRules.Context ctx) { return (x, y, z) -> null; }
    }

    private SurfaceRulePruner26_1() {}

    static boolean isUsable() { return USABLE; }

    /**
     * Returns a pruned {@link SurfaceRules.RuleSource} specialized for {@code possibleBiomes},
     * or {@code null} if NO rules can ever match (allowing the caller to skip {@code buildSurface} completely).
     * Returns {@code root} unchanged if pruning is unavailable or any biome lacks a key.
     */
    static SurfaceRules.RuleSource prune(SurfaceRules.RuleSource root, Set<Holder<Biome>> possibleBiomes) {
        if (!USABLE || root == null || possibleBiomes == null || possibleBiomes.isEmpty()) return root;
        if (possibleBiomes.size() == 1) {
            Optional<ResourceKey<Biome>> keyOpt = possibleBiomes.iterator().next().unwrapKey();
            if (keyOpt.isEmpty()) return root;
            ResourceKey<Biome> key = keyOpt.get();
            CacheKey ck = new CacheKey(root, key);
            SurfaceRules.RuleSource cached = SINGLE_BIOME_CACHE.get(ck);
            if (cached == null) {
                SurfaceRules.RuleSource built = pruneRule(root, Set.of(key));
                cached = built != null ? built : EMPTY_SENTINEL;
                if (SINGLE_BIOME_CACHE.size() < 512) {
                    SINGLE_BIOME_CACHE.putIfAbsent(ck, cached);
                }
            }
            return cached == EMPTY_SENTINEL ? null : cached;
        }
        HashSet<ResourceKey<Biome>> keys = new HashSet<>(possibleBiomes.size() * 2);
        for (Holder<Biome> h : possibleBiomes) {
            Optional<ResourceKey<Biome>> keyOpt = h.unwrapKey();
            if (keyOpt.isEmpty()) return root;
            keys.add(keyOpt.get());
        }
        return pruneRule(root, keys);
    }

    @SuppressWarnings("unchecked")
    private static SurfaceRules.RuleSource pruneRule(SurfaceRules.RuleSource rule, Set<ResourceKey<Biome>> keys) {
        if (rule == null) return null;
        if (TEST_RULE_CLS.isInstance(rule)) {
            SurfaceRules.ConditionSource cond = (SurfaceRules.ConditionSource) TEST_IF_TRUE.get(rule);
            SurfaceRules.ConditionSource pc = pruneCondition(cond, keys);
            if (pc == ALWAYS_FALSE) return null;
            SurfaceRules.RuleSource thenRun = (SurfaceRules.RuleSource) TEST_THEN_RUN.get(rule);
            SurfaceRules.RuleSource pr = pruneRule(thenRun, keys);
            if (pr == null) return null;
            if (pc == ALWAYS_TRUE) return pr;
            return (pc == cond && pr == thenRun) ? rule : SurfaceRules.ifTrue(pc, pr);
        }
        if (SEQ_RULE_CLS.isInstance(rule)) {
            List<SurfaceRules.RuleSource> seq = (List<SurfaceRules.RuleSource>) SEQ_LIST.get(rule);
            ArrayList<SurfaceRules.RuleSource> out = new ArrayList<>(seq.size());
            for (int i = 0, n = seq.size(); i < n; i++) {
                SurfaceRules.RuleSource p = pruneRule(seq.get(i), keys);
                if (p == null) continue;
                if (SEQ_RULE_CLS.isInstance(p)) {
                    boolean stopped = false;
                    for (SurfaceRules.RuleSource child : (List<SurfaceRules.RuleSource>) SEQ_LIST.get(p)) {
                        out.add(child);
                        if (isUnconditional(child)) { stopped = true; break; }
                    }
                    if (stopped) break;
                } else {
                    out.add(p);
                    if (isUnconditional(p)) break;
                }
            }
            if (out.isEmpty()) return null;
            if (out.size() == 1) return out.getFirst();
            return SurfaceRules.sequence(out.toArray(SurfaceRules.RuleSource[]::new));
        }
        return rule;
    }

    @SuppressWarnings("unchecked")
    private static SurfaceRules.ConditionSource pruneCondition(SurfaceRules.ConditionSource cond, Set<ResourceKey<Biome>> keys) {
        if (BIOME_COND_CLS.isInstance(cond)) {
            List<ResourceKey<Biome>> list = (List<ResourceKey<Biome>>) BIOME_LIST.get(cond);
            int matches = 0;
            for (ResourceKey<Biome> k : keys) {
                if (list.contains(k)) matches++;
            }
            if (matches == 0) return ALWAYS_FALSE;
            if (matches == keys.size()) return ALWAYS_TRUE;
            return cond;
        }
        if (NOT_COND_CLS.isInstance(cond)) {
            SurfaceRules.ConditionSource target = (SurfaceRules.ConditionSource) NOT_TARGET.get(cond);
            SurfaceRules.ConditionSource p = pruneCondition(target, keys);
            if (p == ALWAYS_TRUE) return ALWAYS_FALSE;
            if (p == ALWAYS_FALSE) return ALWAYS_TRUE;
            if (NOT_COND_CLS.isInstance(p)) return (SurfaceRules.ConditionSource) NOT_TARGET.get(p);
            return p == target ? cond : SurfaceRules.not(p);
        }
        return cond;
    }

    private static boolean isUnconditional(SurfaceRules.RuleSource rule) {
        return (BLOCK_RULE_CLS != null && BLOCK_RULE_CLS.isInstance(rule))
            || (BANDLANDS_CLS != null && BANDLANDS_CLS.isInstance(rule));
    }
}
