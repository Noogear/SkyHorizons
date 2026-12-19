package dev.skyhorizons.core;

/**
 * Adaptive cold/hot refresh throttle per chunk key.
 * Prevents redstone contraptions or flowing fluids from triggering endless far-chunk rebuilds.
 */
public final class DirtyThrottle {
    public static final long DEFAULT_COLD_REFRESH_NS = 8_000_000_000L;
    static final int MAX_ENTRIES = 16_384;

    public record Config(long coldRefreshNs, long hotRefreshNs, long quietResetNs) {
        public Config {
            if (coldRefreshNs < 0L || hotRefreshNs < coldRefreshNs || quietResetNs < 0L) {
                throw new IllegalArgumentException(
                    "Invalid DirtyThrottle.Config: coldRefreshNs=" + coldRefreshNs
                        + ", hotRefreshNs=" + hotRefreshNs
                        + ", quietResetNs=" + quietResetNs
                );
            }
        }

        public static final Config DEFAULT = new Config(
            DEFAULT_COLD_REFRESH_NS,
            30_000_000_000L,
            60_000_000_000L
        );
    }

    private static final class State {
        boolean hot;
        long deadline = Long.MIN_VALUE;
        long lastRefresh = Long.MIN_VALUE;
    }

    private final Config config;
    private final BoundedLongLruMap<State> states;

    public DirtyThrottle(Config config) {
        this(config, MAX_ENTRIES);
    }

    public DirtyThrottle(Config config, int maxEntries) {
        this.config = config;
        this.states = new BoundedLongLruMap<>(Math.max(16, maxEntries));
    }

    public long onDirty(long pos, long now) {
        State state = getOrCreate(pos);
        coolIfQuiet(state, now);
        if (state.deadline == Long.MIN_VALUE) {
            state.deadline = now + (state.hot ? config.hotRefreshNs() : config.coldRefreshNs());
        }
        return state.deadline;
    }

    public long trip(long pos, long now) {
        State state = getOrCreate(pos);
        state.hot = true;
        if (state.deadline == Long.MIN_VALUE) {
            state.deadline = now + config.hotRefreshNs();
        }
        return state.deadline;
    }

    public void onRebuildStart(long pos, long now) {
        State state = states.touch(pos);
        if (state != null && state.deadline != Long.MIN_VALUE) {
            state.deadline = Long.MIN_VALUE;
            state.lastRefresh = now;
        }
    }

    public boolean isHot(long pos, long now) {
        State state = states.peek(pos);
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
        if (state.hot && state.deadline == Long.MIN_VALUE
            && state.lastRefresh != Long.MIN_VALUE
            && now - state.lastRefresh >= config.quietResetNs()) {
            state.hot = false;
            state.lastRefresh = Long.MIN_VALUE;
        }
    }

    private State getOrCreate(long pos) {
        return states.getOrCreate(pos, State::new);
    }
}
