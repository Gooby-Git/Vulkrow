package dev.elemore.vulkrow.selftest;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Frame-time summary of one telemetry CSV (columns of {@code telemetry.CsvRecorder.HEADER}; frame_ms is column 1).
 * Pure; used by the self-test result writer and its offline test.
 */
public final class CsvSummary {
    public final int frames;
    public final double avgMs, p50Ms, p99Ms, p999Ms, maxMs, avgFps, low1Fps, low01Fps;

    private CsvSummary(int frames, double avgMs, double p50, double p99, double p999, double max) {
        this.frames = frames;
        this.avgMs = avgMs;
        this.p50Ms = p50;
        this.p99Ms = p99;
        this.p999Ms = p999;
        this.maxMs = max;
        this.avgFps = avgMs > 0 ? 1000.0 / avgMs : 0;
        this.low1Fps = p99 > 0 ? 1000.0 / p99 : 0;
        this.low01Fps = p999 > 0 ? 1000.0 / p999 : 0;
    }

    public static CsvSummary of(double[] frameMs, int n) {
        if (n <= 0) return new CsvSummary(0, 0, 0, 0, 0, 0);
        double[] a = Arrays.copyOf(frameMs, n);
        Arrays.sort(a);
        double sum = 0;
        for (double v : a) sum += v;
        return new CsvSummary(n, sum / n, q(a, 0.50), q(a, 0.99), q(a, 0.999), a[n - 1]);
    }

    private static double q(double[] sorted, double p) {
        int i = (int) Math.min(sorted.length - 1, Math.floor(p * sorted.length));
        return sorted[i];
    }

    /** Reads the csv; rows with an empty or unparsable frame_ms are skipped. */
    public static CsvSummary read(Path csv) throws IOException {
        double[] v = new double[1 << 16];
        int n = 0;
        try (BufferedReader r = Files.newBufferedReader(csv)) {
            String line = r.readLine(); // header
            while ((line = r.readLine()) != null) {
                int a = line.indexOf(',');
                if (a < 0) continue;
                int b = line.indexOf(',', a + 1);
                String f = b < 0 ? line.substring(a + 1) : line.substring(a + 1, b);
                if (f.isEmpty()) continue;
                try {
                    double d = Double.parseDouble(f);
                    if (!(d > 0) || Double.isInfinite(d)) continue;
                    if (n == v.length) v = Arrays.copyOf(v, n * 2);
                    v[n++] = d;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return of(v, n);
    }

    public String line() {
        return String.format(java.util.Locale.ROOT, "frames=%d avg_ms=%.3f p50_ms=%.3f p99_ms=%.3f p99.9_ms=%.3f max_ms=%.3f avg_fps=%.1f low1_fps=%.1f low0.1_fps=%.1f",
                frames, avgMs, p50Ms, p99Ms, p999Ms, maxMs, avgFps, low1Fps, low01Fps);
    }
}
