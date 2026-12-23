package com.taiwanet.kebbi.solo.app;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;

/** 收集耗時（ms），回報中位數與 p95。 */
final class Samples {

    private double[] v = new double[64];
    private int n;

    synchronized void add(double ms) {
        if (n == v.length) {
            v = Arrays.copyOf(v, n * 2);
        }
        v[n++] = ms;
    }

    void since(long startNano) {
        add((System.nanoTime() - startNano) / 1e6);
    }

    synchronized double quantile(double q) {
        if (n == 0) {
            return 0;
        }
        double[] s = Arrays.copyOf(v, n);
        Arrays.sort(s);
        return s[(int) Math.min(n - 1, Math.floor(q * n))];
    }

    synchronized JSONObject json() throws JSONException {
        return new JSONObject().put("n", n).put("median", round(quantile(0.5))).put("p95", round(quantile(0.95)))
                .put("max", round(quantile(1)));
    }

    private static double round(double x) {
        return Math.round(x * 100) / 100.0;
    }
}
