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
    private static final boolean BASS_SWAP_ENABLED = Settings.AUTOMIX_BASS_SWAP.get();
    /**
     * Bass swap needs the track tracking of the analysis to tell the outgoing track apart.
     */
    private static final boolean ANALYSIS_ENABLED = METER_ENABLED || SMART_ENABLED || BASS_SWAP_ENABLED;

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
     * An outro is at least this much quieter than the song. Device logs showed quiet outros
     * 7 to 8 dB below the song, and only the last seconds of a fade-out 10 dB below.
     */
    private static final double OUTRO_DROP_DB = 7.0;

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
    private static final long OUTRO_HOLD_MS = 4_000;

    private static final long SILENCE_FADE_MS = 1_500;
    private static final long OUTRO_FADE_MIN_MS = 4_000;
    private static final long OUTRO_FADE_MAX_MS = 12_000;

    /**
     * Corner of the low shelf that carries kick and bass.
     */
    private static final double BASS_SWAP_CORNER_HZ = 150.0;
    /**
     * How far the bass of a track is lowered while it is swapped out.
     */
    private static final double BASS_SWAP_CUT_DB = -24.0;
    /**
     * The swap happens in this part of the crossfade, so each track keeps its bass
     * while it is the louder one.
     */
    private static final double BASS_SWAP_START = 0.35;
    private static final double BASS_SWAP_END = 0.65;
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

    /**
     * The track of the song that a crossfade fades out, captured when the next song loads.
     */
    private static volatile AudioTrack crossfadeOutgoingTrack;
    /**
     * Uptime of the start of the running crossfade, or 0 if none runs.
     */
    private static volatile long crossfadeStartMs;
    private static volatile long crossfadeDurationMs;
    private static volatile long crossfadeLoadMs;
    /**
     * A crossfade that never reported its end stops swapping after this, so no track keeps a cut bass.
     */
    private static final long BASS_SWAP_EXPIRY_MS = 30_000;
    private static final Map<AudioTrack, BassSwapWriter> bassSwapWriters = new ConcurrentHashMap<>();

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
        if (intoNewPlayer) {
            crossfadeOutgoingTrack = newestTrack;
            crossfadeLoadMs = SystemClock.uptimeMillis();
            crossfadeStartMs = 0;
        }
        if (!ANALYSIS_ENABLED) return;

        song = new SongAnalysis();
        awaitingNewTrack = intoNewPlayer;
    }

    /**
     * Called by Crossfade when the incoming track starts fading in.
     */
    public static void onCrossfadeStarted(long durationMs) {
        crossfadeDurationMs = Math.max(1, durationMs);
        crossfadeStartMs = SystemClock.uptimeMillis();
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
        crossfadeStartMs = 0;
        crossfadeOutgoingTrack = null;
    }

    /**
     * Called by {@link AudioSinkHookPatch} before the audio sink writes to the AudioTrack.
     *
     * @return If the audio has to go through {@link #writeWithBassSwap}.
     */
    public static boolean shouldProcess(AudioTrack track) {
        if (!BASS_SWAP_ENABLED) return false;
        if (crossfadeOutgoingTrack != null) return true;
        // Finishes writing audio that was already filtered.
        BassSwapWriter writer = bassSwapWriters.get(track);
        return writer != null && writer.hasPending();
    }

    /**
     * Writes the audio with the bass of the track lowered for the part of the crossfade it is in.
     * Called instead of {@code AudioTrack.write} and behaves the same: the buffer position
     * advances by the bytes written.
     */
    public static int writeWithBassSwap(AudioTrack track, ByteBuffer buffer, int sizeInBytes, int writeMode) {
        try {
            BassSwapWriter writer = bassSwapWriters.get(track);
            if (writer == null) {
                if (bassSwapWriters.size() >= 4) bassSwapWriters.clear();
                writer = new BassSwapWriter(track);
                bassSwapWriters.put(track, writer);
            }
            return writer.write(buffer, sizeInBytes, writeMode, bassGainDb(track));
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix bass swap failure", ex);
            return track.write(buffer, sizeInBytes, writeMode);
        }
    }

    /**
     * Gain of the low shelf for the track, 0 dB outside of a crossfade.
     */
    private static double bassGainDb(AudioTrack track) {
        final AudioTrack outgoing = crossfadeOutgoingTrack;
        if (outgoing == null) return 0;
        if (SystemClock.uptimeMillis() - crossfadeLoadMs > BASS_SWAP_EXPIRY_MS) {
            crossfadeOutgoingTrack = null;
            return 0;
        }

        final long start = crossfadeStartMs;
        // The incoming track can play before its fade-in starts, it is silent then.
        final double t = start == 0 ? 0
                : Math.min(1.0, (SystemClock.uptimeMillis() - start) / (double) crossfadeDurationMs);
        final double swap = smoothstep(BASS_SWAP_START, BASS_SWAP_END, t);

        return track == outgoing
                ? BASS_SWAP_CUT_DB * swap
                : BASS_SWAP_CUT_DB * (1.0 - swap);
    }

    private static double smoothstep(double edge0, double edge1, double x) {
        final double t = Math.max(0, Math.min(1, (x - edge0) / (edge1 - edge0)));
        return t * t * (3 - 2 * t);
    }

    /**
     * Filters the audio of one AudioTrack through a low shelf and writes the filtered copy.
     * Only used on that track's playback thread.
     * <p>
     * The audio sink writes without blocking and passes the unwritten rest of the same buffer
     * again, so the filtered copy of that rest is kept and written then. Filtering it a second
     * time would run the filter state over the same samples twice.
     */
    private static final class BassSwapWriter {
        final AudioTrack track;
        final int encoding;
        final int channels;
        final double sampleRate;
        final boolean supported;

        /**
         * Filter state per channel: x1, x2, y1, y2.
         */
        final double[][] state;
        ByteBuffer filtered = ByteBuffer.allocateDirect(0);
        ByteBuffer pendingSource;
        int pendingSourcePosition = -1;

        BassSwapWriter(AudioTrack track) {
            this.track = track;
            this.encoding = track.getAudioFormat();
            this.channels = Math.max(1, track.getChannelCount());
            this.sampleRate = track.getSampleRate();
            this.supported = encoding == AudioFormat.ENCODING_PCM_16BIT
                    || encoding == AudioFormat.ENCODING_PCM_FLOAT;
            this.state = new double[channels][4];
        }

        boolean hasPending() {
            return pendingSource != null && filtered.hasRemaining();
        }

        int write(ByteBuffer buffer, int sizeInBytes, int writeMode, double gainDb) {
            final int position = buffer.position();
            final boolean continuesPending = buffer == pendingSource
                    && position == pendingSourcePosition
                    && filtered.remaining() == sizeInBytes;

            if (!continuesPending) {
                // Nothing to do at 0 dB, and the filter state only matters while it changes the audio.
                if (!supported || Math.abs(gainDb) < 0.05) {
                    pendingSource = null;
                    resetState();
                    return track.write(buffer, sizeInBytes, writeMode);
                }
                filter(buffer, position, sizeInBytes, gainDb);
                pendingSource = buffer;
            }

            final int written = track.write(filtered, filtered.remaining(), writeMode);
            if (written > 0) {
                buffer.position(position + written);
                pendingSourcePosition = position + written;
            }
            if (!filtered.hasRemaining()) pendingSource = null;
            return written;
        }

        private void resetState() {
            for (double[] channelState : state) {
                java.util.Arrays.fill(channelState, 0);
            }
        }

        private void filter(ByteBuffer source, int position, int size, double gainDb) {
            if (filtered.capacity() < size) {
                filtered = ByteBuffer.allocateDirect(size).order(source.order());
            }
            filtered.clear();
            filtered.order(source.order());

            // RBJ audio EQ cookbook low shelf, shelf slope 1.
            final double a = Math.pow(10, gainDb / 40);
            final double w0 = 2 * Math.PI * BASS_SWAP_CORNER_HZ / sampleRate;
            final double cos = Math.cos(w0);
            final double alpha = Math.sin(w0) / 2 * Math.sqrt(2);
            final double sqrtA2Alpha = 2 * Math.sqrt(a) * alpha;
            final double a0 = (a + 1) + (a - 1) * cos + sqrtA2Alpha;
            final double b0 = a * ((a + 1) - (a - 1) * cos + sqrtA2Alpha) / a0;
            final double b1 = 2 * a * ((a - 1) - (a + 1) * cos) / a0;
            final double b2 = a * ((a + 1) - (a - 1) * cos - sqrtA2Alpha) / a0;
            final double a1 = -2 * ((a - 1) + (a + 1) * cos) / a0;
            final double a2 = ((a + 1) + (a - 1) * cos - sqrtA2Alpha) / a0;

            final boolean pcm16 = encoding == AudioFormat.ENCODING_PCM_16BIT;
            final int bytesPerSample = pcm16 ? 2 : 4;
            final int end = position + size - (size % (bytesPerSample * channels));
            int channel = 0;
            for (int i = position; i < end; i += bytesPerSample) {
                final double x = pcm16 ? source.getShort(i) / 32768.0 : source.getFloat(i);
                final double[] s = state[channel];
                final double y = b0 * x + b1 * s[0] + b2 * s[1] - a1 * s[2] - a2 * s[3];
                s[1] = s[0];
                s[0] = x;
                s[3] = s[2];
                s[2] = y;

                if (pcm16) {
                    filtered.putShort((short) Math.max(-32768, Math.min(32767, Math.round(y * 32768.0))));
                } else {
                    filtered.putFloat((float) y);
                }
                if (++channel == channels) channel = 0;
            }
            // A partial frame at the end is passed through unchanged.
            for (int i = end; i < position + size; i++) {
                filtered.put(source.get(i));
            }
            filtered.flip();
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
