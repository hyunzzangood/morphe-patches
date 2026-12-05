/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * Finds the seconds of a song where a voice sings, without separating the stems.
 * <p>
 * A lead vocal is mixed in the center, is harmonic and its harmonics keep moving with the
 * syllables and the melody. Pads are wide or steady, drums are noisy. Each frame of the
 * 250 Hz to 3.5 kHz band scores the share of center energy, times how peaked the spectrum
 * is, times how much the center partials change. Every song is then split at its own level
 * between its low and high scoring seconds, so a song without that contrast stays unknown.
 * Only used for songs decoded ahead of time. Not thread safe.
 */
public final class VocalDetector {
    private static final int WINDOW = 1024;
    private static final double TARGET_RATE = 11025.0;
    private static final double MIN_HZ = 250.0;
    private static final double MAX_HZ = 3500.0;
    private static final int MAX_SECONDS = 15 * 60;
    /**
     * The high scoring seconds must score this much more than the low ones.
     */
    private static final double MIN_CONTRAST = 1.6;
    private static final int MIN_RUN_SECONDS = 2;
    private static final int MAX_GAP_SECONDS = 2;

    private final int decimation;
    private final double rate;
    private final int minBin;
    private final int maxBin;
    private final double[] hann = new double[WINDOW];
    private final double[] mid = new double[WINDOW];
    private final double[] side = new double[WINDOW];
    private final double[] midRe = new double[WINDOW];
    private final double[] midIm = new double[WINDOW];
    private final double[] sideRe = new double[WINDOW];
    private final double[] sideIm = new double[WINDOW];
    private final double[] previousMagnitude = new double[WINDOW / 2];

    private double midSum;
    private double sideSum;
    private int decimationCount;
    private int fill;
    private long framesDone;

    private final double[] secondScore = new double[MAX_SECONDS];
    private final double[] secondPower = new double[MAX_SECONDS];
    private final int[] secondFrames = new int[MAX_SECONDS];
    private boolean stereo;

    public VocalDetector(int sampleRate) {
        decimation = Math.max(1, (int) Math.round(sampleRate / TARGET_RATE));
        rate = (double) sampleRate / decimation;
        minBin = (int) Math.ceil(MIN_HZ * WINDOW / rate);
        maxBin = Math.min(WINDOW / 2 - 1, (int) Math.floor(MAX_HZ * WINDOW / rate));
        for (int i = 0; i < WINDOW; i++) {
            hann[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (WINDOW - 1));
        }
    }

    /**
     * One stereo frame at the original sample rate.
     */
    public void add(double left, double right) {
        if (left != right) stereo = true;
        midSum += (left + right) * 0.5;
        sideSum += (left - right) * 0.5;
        if (++decimationCount < decimation) return;
        mid[fill] = midSum / decimation;
        side[fill] = sideSum / decimation;
        fill++;
        midSum = 0;
        sideSum = 0;
        decimationCount = 0;
        if (fill == WINDOW) {
            analyzeFrame();
            fill = 0;
        }
    }

    private void analyzeFrame() {
        for (int i = 0; i < WINDOW; i++) {
            midRe[i] = mid[i] * hann[i];
            midIm[i] = 0;
            sideRe[i] = side[i] * hann[i];
            sideIm[i] = 0;
        }
        KeyAnalyzer.fft(midRe, midIm);
        KeyAnalyzer.fft(sideRe, sideIm);

        double bandPower = 0, centerPower = 0, flux = 0, magnitudeSum = 0, logSum = 0;
        final int bins = maxBin - minBin + 1;
        for (int bin = minBin; bin <= maxBin; bin++) {
            final double m2 = midRe[bin] * midRe[bin] + midIm[bin] * midIm[bin];
            final double s2 = sideRe[bin] * sideRe[bin] + sideIm[bin] * sideIm[bin];
            final double m = Math.sqrt(m2);
            bandPower += m2 + s2;
            magnitudeSum += m;
            logSum += Math.log(m + 1e-12);
            if (m2 > 4 * s2) {
                centerPower += m2;
                flux += Math.abs(m - previousMagnitude[bin]);
            }
            previousMagnitude[bin] = m;
        }

        final int second = (int) (framesDone * WINDOW / rate);
        framesDone++;
        if (second >= MAX_SECONDS || bandPower <= 1e-12) return;

        final double arithmeticMean = magnitudeSum / bins;
        final double flatness = arithmeticMean <= 0 ? 1 : Math.exp(logSum / bins) / arithmeticMean;
        final double centerShare = centerPower / bandPower;
        final double change = Math.min(1, flux / (magnitudeSum + 1e-12));
        secondScore[second] += centerShare * (1 - flatness) * change;
        secondPower[second] += bandPower;
        secondFrames[second]++;
    }

    /**
     * @param seconds Length of the song in seconds.
     * @return One bit per second where a voice sings, or null if the song gives no clear answer.
     */
    @Nullable
    public byte[] result(int seconds) {
        seconds = Math.min(seconds, MAX_SECONDS);
        if (!stereo || seconds < 30) return null;

        final double[] score = new double[seconds];
        final double[] levelDb = new double[seconds];
        int counted = 0;
        for (int s = 0; s < seconds; s++) {
            if (secondFrames[s] == 0) {
                levelDb[s] = -180;
                continue;
            }
            score[s] = secondScore[s] / secondFrames[s];
            levelDb[s] = 10 * Math.log10(secondPower[s] / secondFrames[s] + 1e-30);
            counted++;
        }
        if (counted < 30) return null;

        // Seconds that are clearly playing: within 30 dB of the loud part of the song.
        final double[] levels = Arrays.copyOf(levelDb, seconds);
        Arrays.sort(levels);
        final double loud = levels[(int) (seconds * 0.9)];
        final double[] playing = new double[seconds];
        int count = 0;
        for (int s = 0; s < seconds; s++) {
            if (levelDb[s] > loud - 30) playing[count++] = score[s];
        }
        if (count < 30) return null;
        final double[] sorted = Arrays.copyOf(playing, count);
        Arrays.sort(sorted);
        final double low = sorted[(int) (count * 0.2)];
        final double high = sorted[(int) (count * 0.8)];
        if (high <= 0 || high < MIN_CONTRAST * low) return null;
        final double threshold = Math.sqrt(Math.max(low, high * 0.05) * high);

        // Median of three seconds against single loud syllables of a synth.
        final boolean[] vocal = new boolean[seconds];
        for (int s = 0; s < seconds; s++) {
            final double a = score[Math.max(0, s - 1)], b = score[s], c = score[Math.min(seconds - 1, s + 1)];
            final double median = Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
            vocal[s] = levelDb[s] > loud - 30 && median >= threshold;
        }
        // Breaths between lines belong to the section, short blips do not.
        int lastOn = -1;
        for (int s = 0; s < seconds; s++) {
            if (!vocal[s]) continue;
            if (lastOn >= 0 && s - lastOn - 1 <= MAX_GAP_SECONDS) {
                for (int g = lastOn + 1; g < s; g++) vocal[g] = true;
            }
            lastOn = s;
        }
        for (int s = 0; s < seconds; ) {
            if (!vocal[s]) {
                s++;
                continue;
            }
            int end = s;
            while (end < seconds && vocal[end]) end++;
            if (end - s < MIN_RUN_SECONDS) {
                for (int i = s; i < end; i++) vocal[i] = false;
            }
            s = end;
        }

        final byte[] bits = new byte[(seconds + 7) / 8];
        for (int s = 0; s < seconds; s++) {
            if (vocal[s]) bits[s >> 3] |= (byte) (1 << (s & 7));
        }
        return bits;
    }
}
