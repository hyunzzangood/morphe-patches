/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

/**
 * Estimates the key of a song from its chroma, the energy of each of the 12 pitch classes,
 * matched against the Krumhansl-Kessler key profiles.
 * <p>
 * The audio is decimated to about 11 kHz and analyzed in windows of 4096 samples, which
 * resolves the semitones down to about 65 Hz. Only used for songs decoded ahead of time.
 * Not thread safe.
 */
public final class KeyAnalyzer {
    private static final int WINDOW = 4096;
    private static final double TARGET_RATE = 11025.0;
    private static final double MIN_HZ = 65.0;
    private static final double MAX_HZ = 2000.0;

    private static final double[] MAJOR_PROFILE =
            {6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88};
    private static final double[] MINOR_PROFILE =
            {6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17};

    private final int decimation;
    private final int[] binPitchClass;
    private final double[] hann = new double[WINDOW];
    private final double[] frame = new double[WINDOW];
    private final double[] real = new double[WINDOW];
    private final double[] imaginary = new double[WINDOW];
    private final double[] chroma = new double[12];

    private double decimationSum;
    private int decimationCount;
    private int frameFill;
    private int frames;

    public KeyAnalyzer(int sampleRate) {
        decimation = Math.max(1, (int) Math.round(sampleRate / TARGET_RATE));
        final double rate = (double) sampleRate / decimation;

        binPitchClass = new int[WINDOW / 2];
        for (int bin = 0; bin < WINDOW / 2; bin++) {
            final double hz = bin * rate / WINDOW;
            if (hz < MIN_HZ || hz > MAX_HZ) {
                binPitchClass[bin] = -1;
            } else {
                final long midi = Math.round(12 * Math.log(hz / 440.0) / Math.log(2) + 69);
                binPitchClass[bin] = (int) (((midi % 12) + 12) % 12);
            }
        }
        for (int i = 0; i < WINDOW; i++) {
            hann[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (WINDOW - 1));
        }
    }

    /**
     * One mono sample at the original sample rate. Averaging the decimation groups is a rough
     * low pass, enough for pitches below 2 kHz.
     */
    public void add(double sample) {
        decimationSum += sample;
        if (++decimationCount < decimation) return;
        frame[frameFill++] = decimationSum / decimation;
        decimationSum = 0;
        decimationCount = 0;
        if (frameFill == WINDOW) {
            analyzeFrame();
            frameFill = 0;
        }
    }

    private void analyzeFrame() {
        for (int i = 0; i < WINDOW; i++) {
            real[i] = frame[i] * hann[i];
            imaginary[i] = 0;
        }
        fft(real, imaginary);
        for (int bin = 1; bin < WINDOW / 2; bin++) {
            final int pitchClass = binPitchClass[bin];
            if (pitchClass < 0) continue;
            final double magnitude = Math.sqrt(real[bin] * real[bin] + imaginary[bin] * imaginary[bin]);
            // Compressed, so a few loud partials do not decide the key alone.
            chroma[pitchClass] += Math.log1p(magnitude);
        }
        frames++;
    }

    /**
     * @return key (pitch class, plus 12 for minor) and the margin of its correlation over the
     * runner-up, or null if too little audio was analyzed.
     */
    public double[] result() {
        if (frames < 20) return null;

        int bestKey = -1;
        double best = -2, second = -2;
        for (int mode = 0; mode < 2; mode++) {
            final double[] profile = mode == 0 ? MAJOR_PROFILE : MINOR_PROFILE;
            for (int tonic = 0; tonic < 12; tonic++) {
                final double correlation = correlation(chroma, profile, tonic);
                if (correlation > best) {
                    second = best;
                    best = correlation;
                    bestKey = tonic + 12 * mode;
                } else if (correlation > second) {
                    second = correlation;
                }
            }
        }
        return new double[]{bestKey, Math.max(0, best - second)};
    }

    /**
     * Pearson correlation of the chroma with the profile of the key on the tonic.
     */
    private static double correlation(double[] chroma, double[] profile, int tonic) {
        double meanChroma = 0, meanProfile = 0;
        for (int i = 0; i < 12; i++) {
            meanChroma += chroma[i];
            meanProfile += profile[i];
        }
        meanChroma /= 12;
        meanProfile /= 12;

        double covariance = 0, varianceChroma = 0, varianceProfile = 0;
        for (int i = 0; i < 12; i++) {
            final double c = chroma[(i + tonic) % 12] - meanChroma;
            final double p = profile[i] - meanProfile;
            covariance += c * p;
            varianceChroma += c * c;
            varianceProfile += p * p;
        }
        final double denominator = Math.sqrt(varianceChroma * varianceProfile);
        return denominator == 0 ? 0 : covariance / denominator;
    }

    /**
     * In-place iterative radix-2 FFT. The length must be a power of two.
     */
    private static void fft(double[] re, double[] im) {
        final int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int length = 2; length <= n; length <<= 1) {
            final double angle = -2 * Math.PI / length;
            final double stepRe = Math.cos(angle), stepIm = Math.sin(angle);
            for (int start = 0; start < n; start += length) {
                double wRe = 1, wIm = 0;
                for (int k = 0; k < length / 2; k++) {
                    final int a = start + k, b = a + length / 2;
                    final double tRe = re[b] * wRe - im[b] * wIm;
                    final double tIm = re[b] * wIm + im[b] * wRe;
                    re[b] = re[a] - tRe;
                    im[b] = im[a] - tIm;
                    re[a] += tRe;
                    im[a] += tIm;
                    final double nextRe = wRe * stepRe - wIm * stepIm;
                    wIm = wRe * stepIm + wIm * stepRe;
                    wRe = nextRe;
                }
            }
        }
    }
}
