/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import android.media.AudioFormat;
import android.media.AudioTrack;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * AutoMix, stage 1: measures the loudness of the audio that is played, as the base for
 * detecting silence and outros. For now it only logs what it measures.
 *
 * Runs on the playback thread of each player, so the work per buffer is one pass over the samples.
 */
@SuppressWarnings("unused")
public final class AutoMixPatch {

    private static final boolean METER_ENABLED = Settings.AUTOMIX_METER.get();

    /**
     * How much audio each log line summarizes.
     */
    private static final long REPORT_INTERVAL_MS = 1000;

    /**
     * Below this the audio is treated as silence.
     */
    private static final double SILENCE_DBFS = -50.0;

    /**
     * Keyed by audio session, which is unique per player. Crossfade runs two players at once.
     */
    private static final Map<Integer, Meter> meters = new ConcurrentHashMap<>();

    private AutoMixPatch() {
    }

    /**
     * Called by {@link AudioSinkHookPatch} after the audio sink wrote audio to the AudioTrack.
     *
     * @param audio Only the written bytes. Owned by the caller, so it is read and not kept.
     */
    public static void onAudioWritten(AudioTrack track, ByteBuffer audio) {
        if (!METER_ENABLED) return;

        try {
            final int session = track.getAudioSessionId();
            Meter meter = meters.get(session);
            if (meter == null || meter.track != track) {
                if (meters.size() > 8) meters.clear();
                meter = new Meter(track, session);
                meters.put(session, meter);
                meter.announce();
            }
            meter.accept(audio);
        } catch (Exception ex) {
            // Info instead of printException, which shows a toast for every buffer.
            Logger.printInfo(() -> "AutoMix meter failure", ex);
        }
    }

    private static String encodingName(int encoding) {
        return switch (encoding) {
            case AudioFormat.ENCODING_PCM_16BIT -> "PCM 16-bit";
            case AudioFormat.ENCODING_PCM_FLOAT -> "PCM float";
            case AudioFormat.ENCODING_PCM_8BIT -> "PCM 8-bit";
            case AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24-bit";
            case AudioFormat.ENCODING_PCM_32BIT -> "PCM 32-bit";
            case AudioFormat.ENCODING_OPUS -> "Opus (offload)";
            case AudioFormat.ENCODING_AAC_LC -> "AAC (offload)";
            default -> "encoding " + encoding;
        };
    }

    private static double toDbfs(double amplitude) {
        return amplitude <= 1e-9 ? -180.0 : 20.0 * Math.log10(amplitude);
    }

    private static final class Meter {
        final AudioTrack track;
        final int session;
        final int encoding;
        final int sampleRate;
        final int channels;
        final boolean supported;

        long samplesInWindow;
        double sumOfSquares;
        double peak;
        long unsupportedBytes;

        Meter(AudioTrack track, int session) {
            this.track = track;
            this.session = session;
            this.encoding = track.getAudioFormat();
            this.sampleRate = track.getSampleRate();
            this.channels = Math.max(1, track.getChannelCount());
            this.supported = encoding == AudioFormat.ENCODING_PCM_16BIT
                    || encoding == AudioFormat.ENCODING_PCM_FLOAT;
        }

        void announce() {
            final String message = String.format(Locale.US,
                    "AutoMix: %s %d Hz %dch, session %d%s",
                    encodingName(encoding), sampleRate, channels, session,
                    supported ? "" : " - not analyzable");
            Logger.printInfo(() -> message);
            // Called on the playback thread.
            Utils.runOnMainThread(() -> Utils.showToastShort(message));
        }

        void accept(ByteBuffer audio) {
            if (!supported) {
                unsupportedBytes += audio.remaining();
                return;
            }

            final int start = audio.position();
            final int end = audio.limit();
            if (encoding == AudioFormat.ENCODING_PCM_16BIT) {
                for (int i = start; i + 1 < end; i += 2) {
                    add(audio.getShort(i) / 32768.0);
                }
            } else {
                for (int i = start; i + 3 < end; i += 4) {
                    add(audio.getFloat(i));
                }
            }

            final long windowSamples = (long) sampleRate * channels * REPORT_INTERVAL_MS / 1000;
            if (samplesInWindow >= windowSamples) report();
        }

        private void add(double sample) {
            sumOfSquares += sample * sample;
            final double magnitude = Math.abs(sample);
            if (magnitude > peak) peak = magnitude;
            samplesInWindow++;
        }

        private void report() {
            final double rmsDb = toDbfs(Math.sqrt(sumOfSquares / samplesInWindow));
            final double peakDb = toDbfs(peak);
            final long headMs = (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000 / sampleRate;

            Logger.printInfo(() -> String.format(Locale.US,
                    "AutoMix meter: session=%d head=%dms rms=%.1fdBFS peak=%.1fdBFS%s",
                    session, headMs, rmsDb, peakDb, rmsDb < SILENCE_DBFS ? " SILENCE" : ""));

            samplesInWindow = 0;
            sumOfSquares = 0;
            peak = 0;
        }
    }
}
