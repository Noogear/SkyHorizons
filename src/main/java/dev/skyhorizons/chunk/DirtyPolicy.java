package dev.skyhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;

// Two-state per-chunk refresh policy:
// - COLD (default): coalesced delta forwarding keeps viewers current; cache rebuilds on a fixed cold interval.
// - HOT (after circuit-breaker trip): delta forwarding stops; fixed full-chunk interval (hotRefreshNs) applies.
// - Returns to COLD after quietResetNs without rebuilds.
public final class DirtyPolicy {
    static final int MAX_ENTRIES = 16_384;
    public static final long DEFAULT_COLD_REFRESH_NS = 8_000_000_000L;
    static final int DELTA_MAX_WINDOWS = 4;

    public record Config(long coldRefreshNs, long hotRefreshNs, long quietResetNs) {
        public Config {
            if (coldRefreshNs < 0 || hotRefreshNs < coldRefreshNs || quietResetNs < 0) {
                throw new IllegalArgumentException(
                    "Invalid refresh policy: require 0 <= coldRefresh <= hotRefresh and quietReset >= 0");
            }
        }
    }

    private static final class State {
        long deadline = Long.MIN_VALUE;
        long lastRefresh = Long.MIN_VALUE;
        boolean hot;
    }

    private final Config config;
    private final Long2ObjectLinkedOpenHashMap<State> states = new Long2ObjectLinkedOpenHashMap<>(256, 0.75f);

    public DirtyPolicy(Config config) {
        this.config = config;
    }

    public long onDirty(long pos, long now) {
        State state = getOrCreate(pos);
        coolIfQuiet(state, now);
        if (state.deadline == Long.MIN_VALUE) {
            state.deadline = now + (state.hot ? config.hotRefreshNs() : config.coldRefreshNs());
        }
        return state.deadline;
    }

    // Circuit-breaker escalation: switches chunk to HOT and schedules a full-chunk rebuild.
    public long trip(long pos, long now) {
        State state = getOrCreate(pos);
        state.hot = true;
        if (state.deadline == Long.MIN_VALUE) {
            state.deadline = now + config.hotRefreshNs();
        }
        return state.deadline;
    }

    public void onRebuildStart(long pos, long now) {
        State state = states.getAndMoveToLast(pos);
        if (state == null || state.deadline == Long.MIN_VALUE) return;
        state.deadline = Long.MIN_VALUE;
        state.lastRefresh = now;
    }

    boolean isHot(long pos, long now) {
        State state = states.get(pos);
        if (state == null || !state.hot) return false;
        coolIfQuiet(state, now);
        return state.hot;
    }

    void clear(long pos) {
        states.remove(pos);
    }

    void clearAll() {
        states.clear();
    }

    int size() {
        return states.size();
    }

    private void coolIfQuiet(State state, long now) {
        if (state.hot
            && state.deadline == Long.MIN_VALUE
            && state.lastRefresh != Long.MIN_VALUE
            && now - state.lastRefresh >= config.quietResetNs()) {
            state.hot = false;
            state.lastRefresh = Long.MIN_VALUE;
        }
    }

    private State getOrCreate(long pos) {
        State state = states.getAndMoveToLast(pos);
        if (state == null) {
            state = new State();
            states.put(pos, state);
            if (states.size() > MAX_ENTRIES) states.removeFirst();
        }
        return state;
    }
}
