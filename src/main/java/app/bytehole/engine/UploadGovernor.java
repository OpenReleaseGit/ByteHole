package app.bytehole.engine;

/**
 * Finds an upload cap that keeps the line responsive.
 *
 * <p>On cable and DSL the uplink is small. Once uploads fill it, the acknowledgements for incoming data queue behind them
 * and downloads slow down. Capping uploads too hard is just as bad, because peers send most to those who send back. So the
 * cap falls only while latency shows the uplink is backed up, and creeps back up otherwise.
 */
public final class UploadGovernor {
    static final int FLOOR = 60_000;
    private static final double CONGESTED_EXTRA_MS = 90;
    private static final double RELAXED_EXTRA_MS = 35;

    private double baselineMs = Double.MAX_VALUE;
    private double peakUpload;
    private double cap; // 0 means unlimited

    /** @return upload limit in bytes per second, 0 for unlimited */
    public int update(double latencyMs, double uploadRate) {
        if (latencyMs <= 0) return limit();
        // Let the baseline drift up slowly so a route change does not look like permanent congestion.
        baselineMs = Math.min(latencyMs, baselineMs == Double.MAX_VALUE ? latencyMs : baselineMs * 1.002);
        peakUpload = Math.max(peakUpload * 0.999, uploadRate);
        double extra = latencyMs - baselineMs;
        double floor = Math.max(FLOOR, peakUpload * 0.4);

        if (extra > CONGESTED_EXTRA_MS && uploadRate > FLOOR) {
            double from = cap > 0 ? Math.min(cap, uploadRate) : uploadRate;
            cap = Math.max(floor, from * 0.85);
        } else if (extra < RELAXED_EXTRA_MS && cap > 0) {
            cap *= 1.05;
            if (cap > peakUpload * 1.5) cap = 0;
        }
        return limit();
    }

    public int limit() {
        return cap <= 0 ? 0 : (int) Math.min(cap, Integer.MAX_VALUE);
    }

    public void reset() {
        baselineMs = Double.MAX_VALUE;
        peakUpload = 0;
        cap = 0;
    }
}
