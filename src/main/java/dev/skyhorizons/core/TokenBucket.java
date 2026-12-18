package dev.skyhorizons.core;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified byte-rate token bucket replacing duplicated {@code Budget} and {@code LocalBudget}.
 * Provides both a thread-safe shared implementation and a zero-overhead single-thread EventLoop implementation.
 */
public interface TokenBucket {
    boolean spend(int bytes, long nowNs);

    void refund(int bytes);

    void updateRate(long bytesPerSecond);

    static TokenBucket shared(long bytesPerSecond) {
        return new Shared(bytesPerSecond);
    }

    static TokenBucket local(long bytesPerSecond) {
        return new Local(bytesPerSecond);
    }

    final class Shared implements TokenBucket {
        private volatile long rate;
        private volatile long burst;
        private final AtomicLong tokens;
        private final AtomicLong lastRefillNs = new AtomicLong(Long.MIN_VALUE);

        Shared(long rate) {
            this.rate = Math.max(1L, rate);
            this.burst = computeBurst(this.rate);
            this.tokens = new AtomicLong(this.burst);
        }

        private static long computeBurst(long rate) {
            return Math.max(65_536L, rate / 4L);
        }

        @Override
        public void updateRate(long bytesPerSecond) {
            long r = Math.max(1L, bytesPerSecond);
            this.rate = r;
            long b = computeBurst(r);
            this.burst = b;
            tokens.getAndUpdate(cur -> Math.min(cur, b));
        }

        @Override
        public boolean spend(int bytes, long nowNs) {
            if (bytes <= 0) return true;
            long prev = lastRefillNs.get();
            if (prev == Long.MIN_VALUE) {
                lastRefillNs.compareAndSet(Long.MIN_VALUE, nowNs);
            } else {
                long dt = nowNs - prev;
                if (dt > 0L) {
                    long r = rate;
                    long add = (long) ((double) dt * (double) r / 1_000_000_000.0);
                    if (add > 0L) {
                        long consumedNs = Math.min(dt, (long) Math.ceil((double) add * 1_000_000_000.0 / (double) r));
                        if (lastRefillNs.compareAndSet(prev, prev + consumedNs)) {
                            long cap = burst;
                            long safeAdd = Math.min(add, cap);
                            tokens.getAndUpdate(cur -> Math.min(cap, cur + safeAdd));
                        }
                    }
                }
            }
            while (true) {
                long cur = tokens.get();
                long cap = burst;
                if (bytes > cap) {
                    if (cur < cap) return false;
                    if (tokens.compareAndSet(cur, 0L)) return true;
                } else {
                    if (cur < bytes) return false;
                    if (tokens.compareAndSet(cur, cur - bytes)) return true;
                }
            }
        }

        @Override
        public void refund(int bytes) {
            if (bytes <= 0) return;
            long cap = burst;
            tokens.getAndUpdate(cur -> Math.min(cap, cur + bytes));
        }
    }

    final class Local implements TokenBucket {
        private long rate;
        private long burst;
        private long tokens;
        private long lastRefillNs = Long.MIN_VALUE;

        Local(long rate) {
            this.rate = Math.max(1L, rate);
            this.burst = Math.max(65_536L, this.rate / 4L);
            this.tokens = this.burst;
        }

        @Override
        public void updateRate(long bytesPerSecond) {
            this.rate = Math.max(1L, bytesPerSecond);
            this.burst = Math.max(65_536L, this.rate / 4L);
            if (this.tokens > this.burst) this.tokens = this.burst;
        }

        @Override
        public boolean spend(int bytes, long nowNs) {
            if (bytes <= 0) return true;
            if (lastRefillNs == Long.MIN_VALUE) {
                lastRefillNs = nowNs;
            } else {
                long dt = nowNs - lastRefillNs;
                if (dt > 0L) {
                    long add = (long) ((double) dt * (double) rate / 1_000_000_000.0);
                    if (add > 0L) {
                        long consumedNs = Math.min(dt, (long) Math.ceil((double) add * 1_000_000_000.0 / (double) rate));
                        tokens = Math.min(burst, tokens + Math.min(add, burst));
                        lastRefillNs += consumedNs;
                    }
                }
            }
            if (bytes > burst) {
                if (tokens < burst) return false;
                tokens = 0L;
                return true;
            }
            if (tokens < bytes) return false;
            tokens -= bytes;
            return true;
        }

        @Override
        public void refund(int bytes) {
            if (bytes <= 0) return;
            tokens = Math.min(burst, tokens + bytes);
        }
    }
}
