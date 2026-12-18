package dev.skyhorizons.core;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/**
 * Adaptive cold/hot refresh throttle per chunk key.
 * Prevents redstone contraptions or flowing fluids from triggering endless far-chunk rebuilds.
 */
public final class DirtyThrottle {
    public static final long DEFAULT_COLD_REFRESH_NS = 5_000_000_000L;

    public record Config(long coldRefreshNs, long hotRefreshNs, long quietResetNs) {
        public static final Config DEFAULT = new Config(
            DEFAULT_COLD_REFRESH_NS,
            30_000_000_000L,
            60_000_000_000L
        );
    }

    private static final class State {
        boolean hot;
        long lastDirtyNs;
        long lastRebuildNs = Long.MIN_VALUE;
    }

    private final Config config;
    private final Long2ObjectOpenHashMap<State> states = new Long2ObjectOpenHashMap<>();

    public DirtyThrottle(Config config) {
        this.config = config;
    }

    public long onDirty(long pos, long now) {
        State state = getOrCreate(pos);
        coolIfQuiet(state, now);
        state.lastDirtyNs = now;
        if (state.lastRebuildNs != Long.MIN_VALUE && now - state.lastRebuildNs < config.hotRefreshNs()) {
            state.hot = true;
        }
        return now + (state.hot ? config.hotRefreshNs() : config.coldRefreshNs());
    }

    public long trip(long pos, long now) {
        State state = getOrCreate(pos);
        state.hot = true;
        state.lastDirtyNs = now;
        return now + config.hotRefreshNs();
    }

    public void onRebuildStart(long pos, long now) {
        State state = states.get(pos);
        if (state == null) return;
        coolIfQuiet(state, now);
        state.lastRebuildNs = now;
    }

    public boolean isHot(long pos, long now) {
        State state = states.get(pos);
        if (state == null) return false;
        coolIfQuiet(state, now);
        return state.hot;
    }

    public void clear(long pos) {
        states.remove(pos);
    }

    public void clearAll() {
        states.clear();
    }

    public int size() {
        return states.size();
    }

    private void coolIfQuiet(State state, long now) {
        if (!state.hot) return;
        if (config.quietResetNs() == 0L || now - state.lastDirtyNs >= config.quietResetNs()) {
            state.hot = false;
            state.lastRebuildNs = Long.MIN_VALUE;
        }
    }

    private State getOrCreate(long pos) {
        State state = states.get(pos);
        if (state == null) {
            state = new State();
            states.put(pos, state);
        }
        return state;
    }
}
