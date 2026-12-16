package app.opendisplay.android;

/**
 * Bounds a media hand-off queue without turning a momentary stall into a
 * session teardown. A full queue first drops the frame (the caller then waits
 * for a keyframe); only a backlog that never drains for {@link #SUSTAINED_NS}
 * retires the UDP session. Not thread-safe; callers hold their own lock.
 */
final class UdpMediaBacklogPolicy {
    enum Decision { ADMIT, DROP, RETIRE }

    static final long SUSTAINED_NS = 500_000_000L;

    private final int limit;
    private boolean saturated;
    private long saturatedSinceNs;

    UdpMediaBacklogPolicy(int limit) {
        this.limit = Math.max(1, limit);
    }

    /** {@code nowNs} is monotonic ({@link System#nanoTime()}). */
    Decision evaluate(int pending, long nowNs) {
        if (pending <= 0) saturated = false;
        if (pending < limit) return Decision.ADMIT;
        if (!saturated) {
            saturated = true;
            saturatedSinceNs = nowNs;
            return Decision.DROP;
        }
        return nowNs - saturatedSinceNs >= SUSTAINED_NS ? Decision.RETIRE : Decision.DROP;
    }

    void reset() {
        saturated = false;
        saturatedSinceNs = 0;
    }
}
