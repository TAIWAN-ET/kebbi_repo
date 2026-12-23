package com.example.myapplication.ondevice;

import java.util.Arrays;
import java.util.Locale;

/** 簡單的延遲統計（中位數、P95、最大），NFR-1 用。 */
public final class LatencyStats {

    private double[] values = new double[64];
    private int n;

    public synchronized void add(double v) {
        if (n == values.length) {
            values = Arrays.copyOf(values, n * 2);
        }
        values[n++] = v;
    }

    public synchronized int count() {
        return n;
    }

    public synchronized double percentile(double p) {
        if (n == 0) {
            return Double.NaN;
        }
        double[] s = Arrays.copyOf(values, n);
        Arrays.sort(s);
        int idx = (int) Math.ceil(p / 100.0 * n) - 1;
        return s[Math.max(0, Math.min(n - 1, idx))];
    }

    public double median() {
        return percentile(50);
    }

    public synchronized void clear() {
        n = 0;
    }

    /** 例：「med 12.3 / p95 20.1 / max 25.0 (n=40)」 */
    public String summary(String unit) {
        return String.format(Locale.US, "med %.2f / p95 %.2f / max %.2f %s (n=%d)",
                median(), percentile(95), percentile(100), unit, count());
    }

    public String json() {
        return String.format(Locale.US, "{\"n\":%d,\"median\":%.3f,\"p95\":%.3f,\"max\":%.3f}",
                count(), nz(median()), nz(percentile(95)), nz(percentile(100)));
    }

    private static double nz(double v) {
        return Double.isNaN(v) ? -1 : v;
    }
}
