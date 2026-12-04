/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * AutoMix: analyzes the audio that is played to choose when and how long Crossfade blends tracks.
 * <p>
 * Stage 2, smart crossfade: the loudness of the playing song is tracked in 100 ms blocks.
 * Near the end of the song, trailing silence starts a short blend right away, and an outro that
 * has fallen well below the song's own loudness starts a long blend that covers the rest of it.
 * Otherwise Crossfade keeps its fixed trigger.
 * <p>
 * Audio arrives on the playback thread of each player and is analyzed there with one pass over
 * the samples. Crossfade polls the results on the main thread.
 */
@SuppressWarnings("unused")
public final class AutoMixPatch {

    private static final boolean METER_ENABLED = Settings.AUTOMIX_METER.get();
    private static final boolean SMART_ENABLED = Settings.AUTOMIX_SMART_CROSSFADE.get();
    private static final boolean ANALYSIS_ENABLED = METER_ENABLED || SMART_ENABLED;

    private static final long BLOCK_MS = 100;
    /**
     * Length of the "now" loudness window.
     */
    private static final int RECENT_BLOCKS = 20;
    private static final long METER_REPORT_MS = 1000;

    /**
     * Below this a block is silence. Also excludes silence from the song loudness.
     */
    private static final double SILENCE_DBFS = -50.0;
    /**
     * An outro is at least this much quieter than the song.
     */
    private static final double OUTRO_DROP_DB = 10.0;

    /**
     * Less analyzed audio than this, and the song loudness is not trusted.
     */
    private static final long MIN_ANALYZED_MS = 30_000;
    /**
     * Smart triggers are only considered this close to the end of the song.
     */
    private static final long SILENCE_WINDOW_MS = 25_000;
    private static final long OUTRO_WINDOW_MS = 15_000;
    private static final long SILENCE_HOLD_MS = 1_000;
    private static final long OUTRO_HOLD_MS = 1_500;

    private static final long SILENCE_FADE_MS = 1_500;
    private static final long OUTRO_FADE_MIN_MS = 4_000;
    private static final long OUTRO_FADE_MAX_MS = 10_000;
    /**
     * A smart duration that was never cleared by a finished crossfade expires after this.
     */
    private static final long SMART_FADE_EXPIRY_MS = 30_000;

    /**
     * Keyed by AudioTrack, since the players of a crossfade can share an audio session.
     */
    private static final Map<AudioTrack, Meter> meters = new ConcurrentHashMap<>();

    /**
     * The track of the player that started last. Only its audio belongs to the current song.
     */
    private static volatile AudioTrack newestTrack;
    /**
     * Set when a song loads into a new crossfade player, until that player's track appears,
     * so the audio of the outgoing song is not counted for the incoming one.
     */
    private static volatile boolean awaitingNewTrack;
    private static volatile SongAnalysis song = new SongAnalysis();

    private static volatile long smartFadeMs;
    private static volatile long smartFadeSetAtMs;

    private AutoMixPatch() {
    }

    /**
     * Called by {@link AudioSinkHookPatch} after the audio sink wrote audio to the AudioTrack.
     *
     * @param audio Only the written bytes. Owned by the caller, so it is read and not kept.
     */
    public static void onAudioWritten(AudioTrack track, ByteBuffer audio) {
        if (!ANALYSIS_ENABLED) return;

        try {
            Meter meter = meters.get(track);
            if (meter == null) {
                meter = onNewTrack(track);
            }
            meter.accept(audio);
        } catch (Exception ex) {
            // Info instead of printException, which shows a toast for every buffer.
            Logger.printInfo(() -> "AutoMix analysis failure", ex);
        }
    }

    private static Meter onNewTrack(AudioTrack track) {
        // Players are short-lived with crossfade, keep only the recent ones.
        if (meters.size() >= 4) meters.clear();

        Meter meter = new Meter(track);
        meters.put(track, meter);
        newestTrack = track;
        if (awaitingNewTrack) {
            awaitingNewTrack = false;
            song = new SongAnalysis();
        }
        meter.announce();
        return meter;
    }

    /**
     * Called by Crossfade when a song starts loading.
     *
     * @param intoNewPlayer If the song loads into the incoming player of a crossfade.
     */
    public static void onSongLoading(boolean intoNewPlayer) {
        if (!ANALYSIS_ENABLED) return;

        song = new SongAnalysis();
        awaitingNewTrack = intoNewPlayer;
    }

    /**
     * Called by the Crossfade auto-advance monitor on the main thread.
     *
     * @return The crossfade duration to start a smart crossfade now with, or 0 to keep the fixed trigger.
     */
    public static long getSmartTriggerFadeMs(long positionMs, long durationMs) {
        if (!SMART_ENABLED || awaitingNewTrack) return 0;

        final long remaining = durationMs - positionMs;
        if (remaining <= 0 || remaining > SILENCE_WINDOW_MS) return 0;

        final SongAnalysis analysis = song;
        if (analysis.analyzedMs < MIN_ANALYZED_MS) return 0;

        final String reason;
        final long fade;
        if (analysis.silenceMs >= SILENCE_HOLD_MS) {
            reason = "trailing silence";
            fade = SILENCE_FADE_MS;
        } else if (remaining <= OUTRO_WINDOW_MS && analysis.quietMs >= OUTRO_HOLD_MS) {
            reason = "outro";
            final long userFade = Settings.CROSSFADE_DURATION.get().milliseconds;
            fade = Math.max(userFade, Math.max(OUTRO_FADE_MIN_MS, Math.min(OUTRO_FADE_MAX_MS, remaining)));
        } else {
            return 0;
        }

        smartFadeMs = fade;
        smartFadeSetAtMs = SystemClock.uptimeMillis();

        final String message = String.format(Locale.US,
                "AutoMix: %s, blending %.1fs with %.1fs left (song %.1f dBFS, now %.1f dBFS)",
                reason, fade / 1000.0, remaining / 1000.0, analysis.bodyDb, analysis.recentDb);
        Logger.printInfo(() -> message);
        if (METER_ENABLED) Utils.showToastShort(message);

        return fade;
    }

    /**
     * Called by the Crossfade auto-advance monitor when it falls back to its fixed trigger,
     * to show why AutoMix did not start the crossfade.
     */
    public static void onFixedTrigger(long positionMs, long durationMs, long fadeMs) {
        if (!METER_ENABLED) return;

        final SongAnalysis analysis = song;
        final String reason;
        if (!SMART_ENABLED) {
            reason = "smart crossfade is off";
        } else if (awaitingNewTrack) {
            reason = "no audio of this song yet";
        } else if (analysis.analyzedMs < MIN_ANALYZED_MS) {
            reason = String.format(Locale.US, "only %ds analyzed, needs %ds",
                    analysis.analyzedMs / 1000, MIN_ANALYZED_MS / 1000);
        } else {
            reason = String.format(Locale.US,
                    "no quiet ending (song %.1f dBFS, now %.1f dBFS, needs %.0f dB lower)",
                    analysis.bodyDb, analysis.recentDb, OUTRO_DROP_DB);
        }

        final String message = String.format(Locale.US,
                "AutoMix: fixed %.1fs blend with %.1fs left, %s",
                fadeMs / 1000.0, (durationMs - positionMs) / 1000.0, reason);
        Logger.printInfo(() -> message);
        Utils.showToastShort(message);
    }

    /**
     * Called by Crossfade for the duration of the crossfade it is running.
     *
     * @return The duration chosen by the last smart trigger, or 0 for the user's duration.
     */
    public static long getSmartFadeDurationMs() {
        final long fade = smartFadeMs;
        if (fade <= 0) return 0;
        if (SystemClock.uptimeMillis() - smartFadeSetAtMs > SMART_FADE_EXPIRY_MS) {
            smartFadeMs = 0;
            return 0;
        }
        return fade;
    }

    /**
     * Called by Crossfade when a crossfade ends or is abandoned.
     */
    public static void onCrossfadeFinished() {
        smartFadeMs = 0;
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

    private static double toDb(double power) {
        return power <= 1e-18 ? -180.0 : 10.0 * Math.log10(power);
    }

    /**
     * Loudness of the current song. Written on the playback thread, read on the main thread.
     */
    private static final class SongAnalysis {
        private double loudPowerSum;
        private long loudBlocks;
        private final double[] recent = new double[RECENT_BLOCKS];
        private int recentIndex;
        private int recentCount;
        private double recentPowerSum;

        volatile long analyzedMs;
        /**
         * Mean loudness of the song's non-silent blocks.
         */
        volatile double bodyDb = -180.0;
        /**
         * Mean loudness of the last {@link #RECENT_BLOCKS} blocks.
         */
        volatile double recentDb = -180.0;
        /**
         * How long the audio has been silence, without a break.
         */
        volatile long silenceMs;
        /**
         * How long the recent loudness has been far below the song loudness, without a break.
         */
        volatile long quietMs;

        void addBlock(double power) {
            final double blockDb = toDb(power);

            if (blockDb > SILENCE_DBFS) {
                loudPowerSum += power;
                loudBlocks++;
                bodyDb = toDb(loudPowerSum / loudBlocks);
                silenceMs = 0;
            } else {
                silenceMs += BLOCK_MS;
            }

            recentPowerSum += power - recent[recentIndex];
            recent[recentIndex] = power;
            recentIndex = (recentIndex + 1) % RECENT_BLOCKS;
            if (recentCount < RECENT_BLOCKS) recentCount++;
            final double now = toDb(Math.max(0, recentPowerSum) / recentCount);
            recentDb = now;

            if (loudBlocks > 0 && now <= bodyDb - OUTRO_DROP_DB) {
                quietMs += BLOCK_MS;
            } else {
                quietMs = 0;
            }

            analyzedMs += BLOCK_MS;
        }
    }

    /**
     * Splits the audio of one AudioTrack into blocks. Only used on that track's playback thread.
     */
    private static final class Meter {
        final AudioTrack track;
        final int encoding;
        final int sampleRate;
        final int channels;
        final boolean supported;
        final long samplesPerBlock;

        long blockSamples;
        double blockSumOfSquares;
        double reportPeak;
        long reportBlocks;
        double reportPowerSum;

        Meter(AudioTrack track) {
            this.track = track;
            this.encoding = track.getAudioFormat();
            this.sampleRate = track.getSampleRate();
            this.channels = Math.max(1, track.getChannelCount());
            this.supported = encoding == AudioFormat.ENCODING_PCM_16BIT
                    || encoding == AudioFormat.ENCODING_PCM_FLOAT;
            this.samplesPerBlock = Math.max(1, (long) sampleRate * channels * BLOCK_MS / 1000);
        }

        void announce() {
            final String message = String.format(Locale.US,
                    "AutoMix: %s %d Hz %dch, session %d%s",
                    encodingName(encoding), sampleRate, channels, track.getAudioSessionId(),
                    supported ? "" : " - not analyzable");
            Logger.printInfo(() -> message);
            // Called on the playback thread.
            if (METER_ENABLED) Utils.runOnMainThread(() -> Utils.showToastShort(message));
        }

        void accept(ByteBuffer audio) {
            if (!supported) return;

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
        }

        private void add(double sample) {
            blockSumOfSquares += sample * sample;
            final double magnitude = Math.abs(sample);
            if (magnitude > reportPeak) reportPeak = magnitude;
            if (++blockSamples >= samplesPerBlock) endBlock();
        }

        private void endBlock() {
            final double power = blockSumOfSquares / blockSamples;
            blockSamples = 0;
            blockSumOfSquares = 0;

            final boolean currentSong = track == newestTrack && !awaitingNewTrack;
            if (currentSong) song.addBlock(power);

            if (!METER_ENABLED) return;
            reportPowerSum += power;
            if (++reportBlocks * BLOCK_MS >= METER_REPORT_MS) report(currentSong);
        }

        private void report(boolean currentSong) {
            final double rmsDb = toDb(reportPowerSum / reportBlocks);
            final double peakDb = 20.0 * Math.log10(Math.max(reportPeak, 1e-9));
            final long headMs = (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000 / sampleRate;
            final SongAnalysis analysis = song;

            Logger.printInfo(() -> String.format(Locale.US,
                    "AutoMix meter: track=@%x head=%dms rms=%.1f peak=%.1f%s%s",
                    System.identityHashCode(track), headMs, rmsDb, peakDb,
                    rmsDb < SILENCE_DBFS ? " SILENCE" : "",
                    currentSong ? String.format(Locale.US,
                            " | song=%.1f now=%.1f quiet=%dms silent=%dms",
                            analysis.bodyDb, analysis.recentDb, analysis.quietMs, analysis.silenceMs)
                            : " | outgoing"));

            reportBlocks = 0;
            reportPowerSum = 0;
            reportPeak = 0;
        }
    }
}
