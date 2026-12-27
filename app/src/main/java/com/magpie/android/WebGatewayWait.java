package com.magpie.android;

/** One foreground console check. All times use the same monotonic clock. */
final class WebGatewayWait {
    static final long BUDGET_MS = 24_000L;
    private static final long FINAL_TCP_MS = 600L;
    private static final long[] RETRY_DELAYS = {1_000L, 2_000L};

    enum Result { READY, CLOSED, LOST, OCCUPIED, REJECTED, UNVERIFIED, TIMEOUT, PAGE_ERROR, MAINTENANCE }
    enum Port { OPEN, CLOSED, OCCUPIED }

    interface Probe {
        long now();
        void pause(long ms) throws InterruptedException;
        Port port();
        Result http(long deadline);
        void refresh();
    }

    final long start;
    final long deadline;
    volatile int attempts;
    volatile long lastOpen = -1L;
    volatile int rechecks;

    WebGatewayWait(long start) {
        this.start = start;
        deadline = start + BUDGET_MS;
    }

    /** Initial polling plus two spaced rechecks. No new service starts or deadline extensions. */
    Result run(Probe probe) throws InterruptedException {
        Result last = Result.UNVERIFIED;
        int failures = 0;
        for (int phase = 0; phase <= RETRY_DELAYS.length; phase++) {
            long until = phase == 0 ? start + 13_000L : phase == 1 ? start + 18_000L : deadline - FINAL_TCP_MS;
            if (phase != 0) {
                long delay = RETRY_DELAYS[phase - 1];
                if (probe.now() + delay + 500L >= until) continue;
                probe.pause(delay);
            }
            // portOpen uses a 500ms connect timeout. Reserve that time before each call.
            while (probe.now() + 500L < until) {
                if (Thread.interrupted()) throw new InterruptedException();
                rechecks = phase;
                attempts++;
                Port port = probe.port();
                if (port == Port.OCCUPIED) return Result.OCCUPIED;
                if (port == Port.OPEN) {
                    lastOpen = probe.now();
                    if (lastOpen >= until) break;
                    last = probe.http(until);
                    if (Thread.interrupted()) throw new InterruptedException();
                    if (last == Result.READY && probe.now() < until) return Result.READY;
                    if (probe.now() >= until) {
                        last = Result.TIMEOUT;
                        break;
                    }
                    failures++;
                    if (failures == 1 || failures == 4 || failures == 10) probe.refresh();
                } else {
                    last = Result.UNVERIFIED;
                }
                if (phase != 0) break;
                long delay = Math.min(1_500L, 300L * attempts);
                if (probe.now() + delay + 500L >= until) break;
                probe.pause(delay);
            }
        }
        if (Thread.interrupted()) throw new InterruptedException();
        if (probe.now() + 500L > deadline) return Result.TIMEOUT;
        attempts++;
        Port finalPort = probe.port();
        if (probe.now() >= deadline) return Result.TIMEOUT;
        if (finalPort == Port.OCCUPIED) return Result.OCCUPIED;
        if (finalPort == Port.CLOSED) return lastOpen < 0 ? Result.CLOSED : Result.LOST;
        lastOpen = probe.now();
        // TCP reachability alone is never sufficient to load a page.
        return last;
    }
}
