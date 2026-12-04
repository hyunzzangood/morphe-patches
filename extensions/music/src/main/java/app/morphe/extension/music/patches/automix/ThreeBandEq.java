/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import java.util.Arrays;

/**
 * The three band EQ of a DJ mixer: a low shelf for kick and bass, a wide peak for the mids
 * where vocals and chords are, and a high shelf for hats and air.
 * Biquads from the RBJ audio EQ cookbook, per channel. Not thread safe.
 */
public final class ThreeBandEq {
    private static final double LOW_HZ = 200;
    private static final double MID_HZ = 1000;
    private static final double MID_Q = 0.7;
    private static final double HIGH_HZ = 4000;
    private static final double FLAT_DB = 0.05;

    private final double sampleRate;
    private final int channels;
    /**
     * Per band: b0, b1, b2, a1, a2.
     */
    private final double[][] coefficients = new double[3][5];
    /**
     * Per band and channel: x1, x2, y1, y2.
     */
    private final double[][][] state;
    private final double[] gains = {Double.NaN, Double.NaN, Double.NaN};
    private boolean flat = true;

    public ThreeBandEq(double sampleRate, int channels) {
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.state = new double[3][channels][4];
    }

    public boolean isFlat() {
        return flat;
    }

    public void reset() {
        for (double[][] band : state) {
            for (double[] channel : band) Arrays.fill(channel, 0);
        }
    }

    /**
     * Gains in dB of the low, mid and high band.
     */
    public void setGains(double[] gainsDb) {
        flat = true;
        for (int band = 0; band < 3; band++) {
            if (Math.abs(gainsDb[band]) >= FLAT_DB) flat = false;
            if (Math.abs(gainsDb[band] - gains[band]) < 0.01) continue;
            gains[band] = gainsDb[band];
            design(band, gainsDb[band]);
        }
    }

    private void design(int band, double gainDb) {
        final double a = Math.pow(10, gainDb / 40);
        final double hz = band == 0 ? LOW_HZ : band == 1 ? MID_HZ : HIGH_HZ;
        final double w0 = 2 * Math.PI * hz / sampleRate;
        final double cos = Math.cos(w0), sin = Math.sin(w0);
        double b0, b1, b2, a0, a1, a2;
        if (band == 1) {
            final double alpha = sin / (2 * MID_Q);
            b0 = 1 + alpha * a;
            b1 = -2 * cos;
            b2 = 1 - alpha * a;
            a0 = 1 + alpha / a;
            a1 = -2 * cos;
            a2 = 1 - alpha / a;
        } else {
            // Shelf slope 1.
            final double alpha = sin / 2 * Math.sqrt(2);
            final double twoSqrtAAlpha = 2 * Math.sqrt(a) * alpha;
            if (band == 0) {
                b0 = a * ((a + 1) - (a - 1) * cos + twoSqrtAAlpha);
                b1 = 2 * a * ((a - 1) - (a + 1) * cos);
                b2 = a * ((a + 1) - (a - 1) * cos - twoSqrtAAlpha);
                a0 = (a + 1) + (a - 1) * cos + twoSqrtAAlpha;
                a1 = -2 * ((a - 1) + (a + 1) * cos);
                a2 = (a + 1) + (a - 1) * cos - twoSqrtAAlpha;
            } else {
                b0 = a * ((a + 1) + (a - 1) * cos + twoSqrtAAlpha);
                b1 = -2 * a * ((a - 1) + (a + 1) * cos);
                b2 = a * ((a + 1) + (a - 1) * cos - twoSqrtAAlpha);
                a0 = (a + 1) - (a - 1) * cos + twoSqrtAAlpha;
                a1 = 2 * ((a - 1) - (a + 1) * cos);
                a2 = (a + 1) - (a - 1) * cos - twoSqrtAAlpha;
            }
        }
        final double[] c = coefficients[band];
        c[0] = b0 / a0;
        c[1] = b1 / a0;
        c[2] = b2 / a0;
        c[3] = a1 / a0;
        c[4] = a2 / a0;
    }

    public double process(double x, int channel) {
        double y = x;
        for (int band = 0; band < 3; band++) {
            if (Math.abs(gains[band]) < FLAT_DB) continue;
            final double[] c = coefficients[band];
            final double[] s = state[band][channel];
            final double out = c[0] * y + c[1] * s[0] + c[2] * s[1] - c[3] * s[2] - c[4] * s[3];
            s[1] = s[0];
            s[0] = y;
            s[3] = s[2];
            s[2] = out;
            y = out;
        }
        return y;
    }
}
