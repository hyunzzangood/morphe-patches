/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.automix.SongAnalysis.BLOCK_MS;
import static app.morphe.extension.music.patches.automix.SongAnalysis.HOP_MS;
import static app.morphe.extension.music.patches.automix.SongAnalysis.OUTRO_DROP_DB;
import static app.morphe.extension.music.patches.automix.SongAnalysis.SILENCE_DBFS;
import static app.morphe.extension.music.patches.automix.SongAnalysis.toDb;

import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import app.morphe.extension.music.patches.automix.FeatureCache;
import app.morphe.extension.music.patches.automix.SongAnalysis;
import app.morphe.extension.music.patches.automix.SongFeatures;
import app.morphe.extension.music.patches.automix.TempoMatcher;
import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.music.shared.VideoInformation;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * AutoMix: analyzes the audio that is played to choose when and how long Crossfade blends tracks,
 * and swaps the bass of the two tracks during the blend.
 * <p>
 * Each AudioTrack gets a {@link Meter} that analyzes its audio into a {@link SongAnalysis}.
 * The outgoing track of a crossfade keeps analyzing its song until it stops, so the end of the
 * song is still observed. Once a track stops, what was learned is stored per video id in the
 * {@link FeatureCache}, and the next time the song plays its learned outro or sound end starts
 * the crossfade. Songs that are not known yet use the live loudness: trailing silence or a
 * quiet outro near the end.
 */
@SuppressWarnings("unused")
public final class AutoMixPatch {

    private static final boolean METER_ENABLED = Settings.AUTOMIX_METER.get();
    private static final boolean SMART_ENABLED = Settings.AUTOMIX_SMART_CROSSFADE.get();
    private static final boolean BASS_SWAP_ENABLED = Settings.AUTOMIX_BASS_SWAP.get();
    private static final boolean TEMPO_MATCH_ENABLED = Settings.AUTOMIX_TEMPO_MATCH.get();
    /**
     * Bass swap needs the track tracking of the analysis to tell the outgoing track apart.
     */
    private static final boolean ANALYSIS_ENABLED = METER_ENABLED || SMART_ENABLED || BASS_SWAP_ENABLED
            || TEMPO_MATCH_ENABLED;

    private static final long METER_REPORT_MS = 1000;
    /**
     * Corner of the low pass that leaves kick and bass for the onset detection.
     */
    private static final double ONSET_LOW_PASS_HZ = 200.0;
    /**
     * A track that wrote nothing for this long has stopped.
     */
    private static final long TRACK_STOPPED_MS = 3_000;

    /**
     * Less analyzed audio than this, and the live song loudness is not trusted.
     */
    private static final long MIN_ANALYZED_MS = 30_000;
    /**
     * Live triggers are only considered this close to the end of the song.
     */
    private static final long SILENCE_WINDOW_MS = 25_000;
    private static final long OUTRO_WINDOW_MS = 15_000;
    private static final long SILENCE_HOLD_MS = 1_000;
    private static final long OUTRO_HOLD_MS = 4_000;

    private static final long SILENCE_FADE_MS = 1_500;
    private static final long OUTRO_FADE_MIN_MS = 4_000;
    private static final long OUTRO_FADE_MAX_MS = 12_000;
    /**
     * A learned outro starts the crossfade at most this long before the sound ends,
     * so a long quiet ending is not cut off entirely.
     */
    private static final long LEARNED_OUTRO_MAX_LEAD_MS = 20_000;
    /**
     * A smart duration that was never cleared by a finished crossfade expires after this.
     */
    private static final long SMART_FADE_EXPIRY_MS = 30_000;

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
     * A crossfade that never reported its end stops swapping after this, so no track keeps a cut bass.
     */
    private static final long BASS_SWAP_EXPIRY_MS = 30_000;

    /**
     * Keyed by AudioTrack, since the players of a crossfade can share an audio session.
     */
    private static final Map<AudioTrack, Meter> meters = new ConcurrentHashMap<>();
    private static final Map<AudioTrack, BassSwapWriter> bassSwapWriters = new ConcurrentHashMap<>();
    private static final ExecutorService learner = Executors.newSingleThreadExecutor();

    /**
     * The meter of the track that started last. It plays the current song.
     */
    @Nullable
    private static volatile Meter newestMeter;
    /**
     * Set when a song loads into a new crossfade player, until that player's track appears.
     */
    private static volatile boolean awaitingNewTrack;
    /**
     * The analysis of the current song. A placeholder while {@link #awaitingNewTrack}.
     */
    private static volatile SongAnalysis song = new SongAnalysis(false);

    private static volatile long smartFadeMs;
    private static volatile long smartFadeSetAtMs;

    @Nullable
    private static String cachedVideoId;
    @Nullable
    private static SongFeatures cachedFeatures;

    /**
     * The track of the song that a crossfade fades out, captured when the next song loads.
     */
    @Nullable
    private static volatile AudioTrack crossfadeOutgoingTrack;
    /**
     * Uptime of the start of the running crossfade, or 0 if none runs.
     */
    private static volatile long crossfadeStartMs;
    private static volatile long crossfadeDurationMs;
    private static volatile long crossfadeLoadMs;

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
        // Tracks of released players that were not swept yet.
        if (meters.size() >= 6) {
            for (Meter old : meters.values()) learnAsync(old.song);
            meters.clear();
        }

        // A track recreated in the middle of a song is noticed by the timeline check of the analysis.
        Meter meter = new Meter(track, new SongAnalysis(true));
        meters.put(track, meter);
        newestMeter = meter;
        awaitingNewTrack = false;
        song = meter.song;
        meter.announce();
        return meter;
    }

    /**
     * Called by Crossfade when a song starts loading.
     *
     * @param intoNewPlayer If the song loads into the incoming player of a crossfade.
     */
    public static void onSongLoading(boolean intoNewPlayer) {
        final Meter current = newestMeter;
        if (intoNewPlayer) {
            crossfadeOutgoingTrack = current == null ? null : current.track;
            crossfadeLoadMs = SystemClock.uptimeMillis();
            crossfadeStartMs = 0;
        }
        if (!ANALYSIS_ENABLED) return;

        if (intoNewPlayer) {
            // The outgoing meter keeps analyzing its song until its track stops.
            awaitingNewTrack = true;
            song = new SongAnalysis(false);
        } else if (current != null) {
            // The next song continues in the same track.
            learnAsync(current.song);
            current.song = new SongAnalysis(false);
            song = current.song;
        }
    }

    /**
     * Called by Crossfade when the incoming track starts fading in.
     */
    public static void onCrossfadeStarted(long durationMs) {
        crossfadeDurationMs = Math.max(1, durationMs);
        crossfadeStartMs = SystemClock.uptimeMillis();
        if (TEMPO_MATCH_ENABLED) startTempoMatch();
    }

    private static final TempoMatcher.Crossfade tempoCrossfade = new TempoMatcher.Crossfade() {
        @Nullable
        @Override
        public AudioTrack incomingTrack() {
            final Meter meter = newestMeter;
            return awaitingNewTrack || meter == null ? null : meter.track;
        }

        @Override
        public boolean isRunning() {
            return crossfadeOutgoingTrack != null;
        }
    };

    /**
     * Main thread, when a crossfade starts.
     */
    private static void startTempoMatch() {
        String skipped;
        try {
            skipped = tryStartTempoMatch();
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix tempo start failure", ex);
            skipped = "error";
        }
        if (skipped == null) return;

        final String message = "AutoMix: tempo not matched, " + skipped;
        Logger.printInfo(() -> message);
        if (METER_ENABLED) Utils.showToastShort(message);
    }

    /**
     * @return Why the tempo is not matched, or null if matching started.
     */
    @Nullable
    private static String tryStartTempoMatch() {
        final AudioTrack outgoingTrack = crossfadeOutgoingTrack;
        final Meter outgoingMeter = outgoingTrack == null ? null : meters.get(outgoingTrack);
        if (outgoingMeter == null) return "no outgoing track";
        final SongAnalysis outgoing = outgoingMeter.song;
        if (!outgoing.hasSongTimeline()) return "the song was seeked or resumed";

        // Outgoing tempo: learned, or estimated from what has played.
        double outBpm, outBeatMs, outConfidence;
        final SongFeatures outLearned = FeatureCache.get(outgoing.videoId);
        if (outLearned != null && outLearned.bpm > 0 && outLearned.bpmConfidence >= TempoMatcher.MIN_CONFIDENCE) {
            outBpm = outLearned.bpm;
            outBeatMs = outLearned.beatOffsetMs;
            outConfidence = outLearned.bpmConfidence;
        } else {
            final double[] estimate = outgoing.estimateTempoNow();
            if (estimate == null) return "no tempo in this song";
            outBpm = estimate[0];
            outBeatMs = estimate[1];
            outConfidence = estimate[2];
        }
        if (outConfidence < TempoMatcher.MIN_CONFIDENCE) {
            return String.format(Locale.US, "unclear tempo of this song (%.0f BPM, conf %.2f)", outBpm, outConfidence);
        }

        // Incoming tempo: only learned, its audio has barely started.
        final String incomingId = VideoInformation.getVideoId();
        if (incomingId.isEmpty() || incomingId.equals(outgoing.videoId)) return "next song unknown";
        final SongFeatures inLearned = FeatureCache.get(incomingId);
        if (inLearned == null || inLearned.bpm <= 0) return "next song not learned yet";
        if (inLearned.bpmConfidence < TempoMatcher.MIN_CONFIDENCE) {
            return String.format(Locale.US, "unclear tempo of next song (%.0f BPM, conf %.2f)",
                    inLearned.bpm, inLearned.bpmConfidence);
        }

        final double outBpmFinal = outBpm;
        final boolean started = TempoMatcher.start(outgoingTrack, outBpm, outBeatMs,
                inLearned.bpm, inLearned.beatOffsetMs, tempoCrossfade, METER_ENABLED);
        if (!started) {
            return String.format(Locale.US, "tempos too far apart (%.0f and %.0f BPM)", outBpm, inLearned.bpm);
        }

        final String message = String.format(Locale.US, "AutoMix: matching %.1f BPM to %.1f BPM",
                inLearned.bpm, outBpmFinal);
        Logger.printInfo(() -> message);
        if (METER_ENABLED) Utils.showToastShort(message);
        return null;
    }

    private static void learnAsync(SongAnalysis analysis) {
        if (!SMART_ENABLED || !analysis.freshTrack) return;
        learner.execute(() -> {
            try {
                SongFeatures features = analysis.computeFeatures(System.currentTimeMillis() / 1000);
                if (features == null) return;
                FeatureCache.put(analysis.videoId, features);
                if (METER_ENABLED) {
                    Utils.runOnMainThread(() -> Utils.showToastShort("AutoMix: learned " + features));
                }
            } catch (Exception ex) {
                Logger.printInfo(() -> "AutoMix learn failure", ex);
            }
        });
    }

    /**
     * Learns the songs of tracks that stopped playing.
     */
    private static void sweepStoppedTracks() {
        final long now = SystemClock.uptimeMillis();
        for (Iterator<Meter> it = meters.values().iterator(); it.hasNext(); ) {
            Meter meter = it.next();
            if (meter != newestMeter && now - meter.lastWriteMs > TRACK_STOPPED_MS) {
                it.remove();
                learnAsync(meter.song);
            }
        }
    }

    @Nullable
    private static SongFeatures learnedFeatures(String videoId, long durationMs) {
        if (!videoId.equals(cachedVideoId)) {
            cachedVideoId = videoId;
            cachedFeatures = FeatureCache.get(videoId);
        }
        final SongFeatures features = cachedFeatures;
        // Another upload or edit of the song.
        if (features == null || Math.abs(features.durationMs - durationMs) > 2000) return null;
        return features;
    }

    /**
     * Called by the Crossfade auto-advance monitor on the main thread about every 100 ms.
     *
     * @return The crossfade duration to start a smart crossfade now with, or 0 to keep the fixed trigger.
     */
    public static long getSmartTriggerFadeMs(long positionMs, long durationMs) {
        if (!SMART_ENABLED) return 0;
        sweepStoppedTracks();
        if (awaitingNewTrack) return 0;

        final SongAnalysis analysis = song;
        final String videoId = VideoInformation.getVideoId();
        analysis.onPlayerPosition(positionMs, durationMs, videoId);

        final long remaining = durationMs - positionMs;
        if (remaining <= 0) return 0;
        final long userFade = Settings.CROSSFADE_DURATION.get().milliseconds;

        final String reason;
        final long fade;
        final SongFeatures learned = learnedFeatures(videoId, durationMs);
        final boolean knowsEnding = learned != null && (learned.outroStartMs > 0 || learned.soundEndMs > 0);
        if (knowsEnding) {
            final long soundEnd = learned.soundEndMs > 0 ? learned.soundEndMs : durationMs;
            final long trigger;
            if (learned.outroStartMs > 0) {
                trigger = Math.max(learned.outroStartMs, soundEnd - LEARNED_OUTRO_MAX_LEAD_MS);
            } else {
                trigger = soundEnd - userFade;
            }
            if (positionMs < trigger) return 0;

            final long left = Math.max(0, soundEnd - positionMs);
            if (learned.outroStartMs > 0) {
                reason = "learned outro";
                fade = Math.max(userFade, Math.max(OUTRO_FADE_MIN_MS, Math.min(OUTRO_FADE_MAX_MS, left)));
            } else {
                reason = "learned sound end";
                fade = Math.max(SILENCE_FADE_MS, Math.min(userFade, left + SILENCE_FADE_MS));
            }
        } else {
            if (remaining > SILENCE_WINDOW_MS || analysis.analyzedMs < MIN_ANALYZED_MS) return 0;

            if (analysis.silenceMs >= SILENCE_HOLD_MS) {
                reason = "trailing silence";
                fade = SILENCE_FADE_MS;
            } else if (remaining <= OUTRO_WINDOW_MS && analysis.quietMs >= OUTRO_HOLD_MS) {
                reason = "outro";
                fade = Math.max(userFade, Math.max(OUTRO_FADE_MIN_MS, Math.min(OUTRO_FADE_MAX_MS, remaining)));
            } else {
                return 0;
            }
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

    /**
     * Analyzes the audio of one AudioTrack. Only used on that track's playback thread,
     * except for {@link #song} and {@link #lastWriteMs}.
     */
    private static final class Meter {
        final AudioTrack track;
        final int encoding;
        final int sampleRate;
        final int channels;
        final boolean supported;
        final int framesPerBlock;
        final int framesPerHop;
        final double lowPassCoefficient;

        /**
         * The song this track plays. Replaced when the next song continues in the same track.
         */
        volatile SongAnalysis song;
        volatile long lastWriteMs;

        int blockFrames;
        double blockSumOfSquares;
        int hopFrames;
        double hopSumOfSquares;
        double lowPass;
        double previousHopDb = -180.0;

        double reportPeak;
        long reportBlocks;
        double reportPowerSum;

        Meter(AudioTrack track, SongAnalysis song) {
            this.track = track;
            this.song = song;
            this.encoding = track.getAudioFormat();
            this.sampleRate = track.getSampleRate();
            this.channels = Math.max(1, track.getChannelCount());
            this.supported = encoding == AudioFormat.ENCODING_PCM_16BIT
                    || encoding == AudioFormat.ENCODING_PCM_FLOAT;
            this.framesPerBlock = (int) Math.max(1, (long) sampleRate * BLOCK_MS / 1000);
            this.framesPerHop = (int) Math.max(1, (long) sampleRate * HOP_MS / 1000);
            this.lowPassCoefficient = 1 - Math.exp(-2 * Math.PI * ONSET_LOW_PASS_HZ / Math.max(1, sampleRate));
            this.lastWriteMs = SystemClock.uptimeMillis();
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
            lastWriteMs = SystemClock.uptimeMillis();
            if (!supported) return;

            final boolean pcm16 = encoding == AudioFormat.ENCODING_PCM_16BIT;
            final int bytesPerSample = pcm16 ? 2 : 4;
            final int frameBytes = bytesPerSample * channels;
            final int end = audio.limit();
            for (int i = audio.position(); i + frameBytes <= end; i += frameBytes) {
                double sum = 0;
                double sumOfSquares = 0;
                for (int c = 0; c < channels; c++) {
                    final int index = i + c * bytesPerSample;
                    final double sample = pcm16 ? audio.getShort(index) / 32768.0 : audio.getFloat(index);
                    sum += sample;
                    sumOfSquares += sample * sample;
                    final double magnitude = Math.abs(sample);
                    if (magnitude > reportPeak) reportPeak = magnitude;
                }
                addFrame(sum / channels, sumOfSquares);
            }
        }

        private void addFrame(double mono, double sumOfSquares) {
            blockSumOfSquares += sumOfSquares;
            if (++blockFrames >= framesPerBlock) endBlock();

            // Kick and bass carry the beat in most music.
            lowPass += lowPassCoefficient * (mono - lowPass);
            hopSumOfSquares += lowPass * lowPass;
            if (++hopFrames >= framesPerHop) endHop();
        }

        private void endHop() {
            final double hopDb = toDb(hopSumOfSquares / hopFrames);
            hopFrames = 0;
            hopSumOfSquares = 0;
            song.addOnset(Math.max(0, hopDb - previousHopDb));
            previousHopDb = hopDb;
        }

        private void endBlock() {
            final double power = blockSumOfSquares / ((double) blockFrames * channels);
            blockFrames = 0;
            blockSumOfSquares = 0;

            final SongAnalysis analysis = song;
            analysis.addBlock(power);

            if (!METER_ENABLED) return;
            reportPowerSum += power;
            if (++reportBlocks * BLOCK_MS >= METER_REPORT_MS) report(analysis);
        }

        private void report(SongAnalysis analysis) {
            final double rmsDb = toDb(reportPowerSum / reportBlocks);
            final double peakDb = 20.0 * Math.log10(Math.max(reportPeak, 1e-9));
            final long headMs = (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000 / sampleRate;
            final boolean current = this == newestMeter;

            Logger.printInfo(() -> String.format(Locale.US,
                    "AutoMix meter: track=@%x head=%dms rms=%.1f peak=%.1f%s | %s song=%.1f now=%.1f quiet=%dms silent=%dms",
                    System.identityHashCode(track), headMs, rmsDb, peakDb,
                    rmsDb < SILENCE_DBFS ? " SILENCE" : "",
                    current ? "current" : "outgoing",
                    analysis.bodyDb, analysis.recentDb, analysis.quietMs, analysis.silenceMs));

            reportBlocks = 0;
            reportPowerSum = 0;
            reportPeak = 0;
        }
    }
}
