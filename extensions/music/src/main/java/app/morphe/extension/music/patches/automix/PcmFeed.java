/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import static app.morphe.extension.music.patches.automix.SongAnalysis.BLOCK_MS;
import static app.morphe.extension.music.patches.automix.SongAnalysis.HOP_MS;
import static app.morphe.extension.music.patches.automix.SongAnalysis.toDb;

import android.media.AudioFormat;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;

/**
 * Turns PCM into the loudness blocks and onset hops of a {@link SongAnalysis}.
 * Used for the audio that plays and for songs analyzed ahead of time, so both learn the same way.
 * Not thread safe, one feed per audio stream.
 */
public final class PcmFeed {

    public interface BlockListener {
        /**
         * @param power Mean power of the samples of a block that just ended.
         */
        void onBlock(double power);
    }

    /**
     * Corner of the low pass that leaves kick and bass for the onset detection.
     */
    private static final double ONSET_LOW_PASS_HZ = 200.0;

    public final int sampleRate;
    public final int channels;
    private final int framesPerBlock;
    private final int framesPerHop;
    private final double lowPassCoefficient;

    private int blockFrames;
    private double blockSumOfSquares;
    private int hopFrames;
    private double hopSumOfSquares;
    private double hopFullSumOfSquares;
    private double lowPass;
    private double lowEnvelope;
    private double fullEnvelope;
    private final double envelopeCoefficient;
    private double highSplit;
    private final double highSplitCoefficient;
    private double previousHopDb = -180.0;
    private double previousFullHopDb = -180.0;

    /**
     * Receives the mono audio for the key, if set.
     */
    @Nullable
    public KeyAnalyzer keyAnalyzer;
    /**
     * Receives the first two channels for the vocals, if set.
     */
    @Nullable
    public VocalDetector vocalDetector;

    /**
     * Largest sample magnitude since it was last reset by the caller.
     */
    public double peak;

    public PcmFeed(int sampleRate, int channels) {
        this.sampleRate = Math.max(1, sampleRate);
        this.channels = Math.max(1, channels);
        this.framesPerBlock = (int) Math.max(1, (long) this.sampleRate * BLOCK_MS / 1000);
        this.framesPerHop = (int) Math.max(1, (long) this.sampleRate * HOP_MS / 1000);
        this.lowPassCoefficient = 1 - Math.exp(-2 * Math.PI * ONSET_LOW_PASS_HZ / this.sampleRate);
        this.highSplitCoefficient = 1 - Math.exp(-2 * Math.PI * 1500.0 / this.sampleRate);
        // 10 ms time constant.
        this.envelopeCoefficient = 1 - Math.exp(-1.0 / (this.sampleRate * 0.010));
    }

    public static boolean isSupported(int encoding) {
        return encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT;
    }

    /**
     * Feeds the interleaved PCM between the position and the limit of the buffer,
     * without moving its position.
     */
    public void feed(ByteBuffer pcm, int encoding, SongAnalysis song, @Nullable BlockListener listener) {
        final boolean pcm16 = encoding == AudioFormat.ENCODING_PCM_16BIT;
        final int bytesPerSample = pcm16 ? 2 : 4;
        final int frameBytes = bytesPerSample * channels;
        final int end = pcm.limit();
        for (int i = pcm.position(); i + frameBytes <= end; i += frameBytes) {
            double sum = 0;
            double sumOfSquares = 0;
            double left = 0, right = 0;
            for (int c = 0; c < channels; c++) {
                final int index = i + c * bytesPerSample;
                final double sample = pcm16 ? pcm.getShort(index) / 32768.0 : pcm.getFloat(index);
                sum += sample;
                sumOfSquares += sample * sample;
                final double magnitude = Math.abs(sample);
                if (magnitude > peak) peak = magnitude;
                if (c == 0) left = sample;
                if (c == 1) right = sample;
            }
            if (vocalDetector != null) vocalDetector.add(left, channels >= 2 ? right : left);
            addFrame(sum / channels, sumOfSquares, song, listener);
        }
    }

    private void addFrame(double mono, double sumOfSquares, SongAnalysis song, @Nullable BlockListener listener) {
        blockSumOfSquares += sumOfSquares;
        if (++blockFrames >= framesPerBlock) {
            final double power = blockSumOfSquares / ((double) blockFrames * channels);
            blockFrames = 0;
            blockSumOfSquares = 0;
            song.addBlock(power);
            if (listener != null) listener.onBlock(power);
        }

        if (keyAnalyzer != null) keyAnalyzer.add(mono);

        // Kick and bass carry the beat in most music. The full band also has the snares,
        // claps and chord changes that tell the beats of a bar apart.
        // The squared signal is smoothed first: the power of a bass note ripples at twice its
        // frequency, close to the hop rate, which would otherwise look like onsets.
        lowPass += lowPassCoefficient * (mono - lowPass);
        lowEnvelope += envelopeCoefficient * (lowPass * lowPass - lowEnvelope);
        // Snares, claps and hats, without the kick that dominates the power of the full band.
        highSplit += highSplitCoefficient * (mono - highSplit);
        final double high = mono - highSplit;
        fullEnvelope += envelopeCoefficient * (high * high - fullEnvelope);
        hopSumOfSquares += lowEnvelope;
        hopFullSumOfSquares += fullEnvelope;
        if (++hopFrames >= framesPerHop) {
            final double hopDb = toDb(hopSumOfSquares / hopFrames);
            final double fullHopDb = toDb(hopFullSumOfSquares / hopFrames);
            hopFrames = 0;
            hopSumOfSquares = 0;
            hopFullSumOfSquares = 0;
            song.addOnset(Math.max(0, hopDb - previousHopDb), Math.max(0, fullHopDb - previousFullHopDb));
            previousHopDb = hopDb;
            previousFullHopDb = fullHopDb;
        }
    }
}
