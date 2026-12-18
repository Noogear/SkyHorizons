package dev.skyhorizons.stream;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Adaptive RTT-based congestion window for outbound horizon chunks.
 * Uses synthetic ping/pong probes to measure queuing delay and bound bytes queued ahead of gameplay packets.
 */
public final class LinkPacer {
    static final int MIN_WINDOW = 16 * 1024;
    static final int MAX_WINDOW = 256 * 1024;
    private static final long PROBE_INTERVAL = 100_000_000L;
    private static final long GROWTH_DELAY = 30_000_000L;
    private static final long CONGESTION_DELAY = 60_000_000L;
    private static final long PROBE_TIMEOUT = 2_000_000_000L;
    private static final long FALLBACK_RETRY = 5_000_000_000L;
    private static final long FALLBACK_BYTES_PER_SECOND = 128 * 1024;

    private volatile int window = 32 * 1024;
    private int lastPacketBytes;
    private volatile int outstanding;
    private int probeBytes;
    private int probeId;
    private long probeSentAt;
    private volatile long minimumRtt = Long.MAX_VALUE;
    private long nextProbe;
    private volatile boolean fallback;
    private long nextFallbackSend;

    public void reset() {
        window = 32 * 1024;
        lastPacketBytes = 0;
        outstanding = 0;
        probeBytes = 0;
        probeSentAt = 0;
        minimumRtt = Long.MAX_VALUE;
        nextProbe = 0;
        fallback = false;
        nextFallbackSend = 0;
    }

    public int window() { return window; }
    public int outstanding() { return outstanding; }
    public boolean inFallback() { return fallback; }
    public long minRttMillis() { long r = minimumRtt; return r == Long.MAX_VALUE ? -1L : r / 1_000_000L; }

    public void tick(long now) {
        if (probeBytes != 0 && now - probeSentAt >= PROBE_TIMEOUT) {
            outstanding = 0;
            probeBytes = 0;
            window = MIN_WINDOW;
            nextProbe = now + FALLBACK_RETRY;
            if (!fallback) {
                fallback = true;
                nextFallbackSend = now;
            }
        }
    }

    public boolean allows(long now) {
        if (fallback) return now - nextFallbackSend >= 0;
        return outstanding == 0 || Math.max(1, lastPacketBytes) <= window - outstanding;
    }

    public void sent(int bytes, long now) {
        if (bytes <= 0) return;
        lastPacketBytes = bytes;
        if (fallback) {
            nextFallbackSend = now + bytes * 1_000_000_000L / FALLBACK_BYTES_PER_SECOND;
        }
        outstanding += bytes;
    }

    public boolean shouldProbe(long now) {
        return outstanding > 0 && probeBytes == 0
            && (nextProbe == 0 || now - nextProbe >= 0 || (!fallback && !allows(now)));
    }

    public int startProbe(long now) {
        probeBytes = outstanding;
        probeSentAt = now;
        nextProbe = now + PROBE_INTERVAL;
        probeId = ThreadLocalRandom.current().nextInt();
        return probeId;
    }

    public boolean acknowledge(int id) {
        return probeBytes != 0 && probeId == id && acknowledge(id, System.nanoTime());
    }

    public boolean acknowledge(int id, long now) {
        if (probeBytes == 0 || probeId != id) return false;
        long rtt = Math.max(0L, now - probeSentAt);
        if (fallback) {
            fallback = false;
            minimumRtt = rtt;
        } else {
            minimumRtt = Math.min(minimumRtt, rtt);
            long queueDelay = rtt - minimumRtt;
            if (queueDelay > CONGESTION_DELAY) {
                window = Math.max(MIN_WINDOW, window * 2 / 3);
            } else if (queueDelay <= GROWTH_DELAY && outstanding >= window / 2) {
                window = Math.min(MAX_WINDOW, window + Math.max(4 * 1024, window / 4));
            }
        }
        outstanding = Math.max(0, outstanding - probeBytes);
        probeBytes = 0;
        return true;
    }
}
