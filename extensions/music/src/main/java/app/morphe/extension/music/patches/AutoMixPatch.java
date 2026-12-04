/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import static app.morphe.extension.music.patches.automix.SongAnalysis.BLOCK_MS;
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

import app.morphe.extension.music.patches.automix.DjPlan;
import app.morphe.extension.music.patches.automix.FeatureCache;
import app.morphe.extension.music.patches.automix.PcmFeed;
import app.morphe.extension.music.patches.automix.QueuePreAnalyzer;
import app.morphe.extension.music.patches.automix.SongAnalysis;
import app.morphe.extension.music.patches.automix.SongFeatures;
import app.morphe.extension.music.patches.automix.TempoMatcher;
import app.morphe.extension.music.patches.automix.ThreeBandEq;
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
    private static final boolean PREANALYZE_ENABLED = Settings.AUTOMIX_PREANALYZE.get();
    private static final boolean DJ_ENABLED = Settings.AUTOMIX_DJ_TRANSITIONS.get();
    /**
     * A DJ transition is planned this close to the end of the song.
     */
    private static final long DJ_PLAN_WINDOW_MS = 75_000;
    /**
     * Time the next song gets to load before its planned start.
     */
    private static final long DJ_LOAD_LEAD_MS = 6_000;
    /**
     * Bass swap needs the track tracking of the analysis to tell the outgoing track apart.
     */
    private static final boolean ANALYSIS_ENABLED = METER_ENABLED || SMART_ENABLED || BASS_SWAP_ENABLED
            || TEMPO_MATCH_ENABLED;

    private static final long METER_REPORT_MS = 1000;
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
    private static final Map<AudioTrack, EqWriter> bassSwapWriters = new ConcurrentHashMap<>();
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

    /**
     * The DJ transition planned for the end of the current song, its key, and whether
     * its crossfade was triggered and started.
     */
    @Nullable
    private static volatile DjPlan djPlan;
    @Nullable
    private static String djPlanKey;
    private static volatile boolean djPlanArmed;
    private static volatile long djStartMs;
    /**
     * Song position the next song starts from, its playback head counts from there.
     */
    private static volatile long djIncomingStartPositionMs;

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
     * Injection point. Called with the window of the queue that the app shows to media controllers,
     * which starts at the current song.
     */
    public static void onQueueWindow(@Nullable java.util.List<?> items) {
        if (!PREANALYZE_ENABLED) return;
        try {
            QueuePreAnalyzer.onQueueWindow(items, VideoInformation.getVideoId(), METER_ENABLED);
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix queue failure", ex);
        }
    }

    /**
     * Called by Crossfade when the incoming track starts fading in.
     */
    public static void onCrossfadeStarted(long durationMs) {
        crossfadeDurationMs = Math.max(1, durationMs);
        crossfadeStartMs = SystemClock.uptimeMillis();

        final DjPlan plan = djPlan;
        if (djPlanArmed && plan != null) {
            djStartMs = crossfadeStartMs;
            final AudioTrack outgoingTrack = crossfadeOutgoingTrack;
            final Meter outgoingMeter = outgoingTrack == null ? null : meters.get(outgoingTrack);
            final boolean locked = outgoingMeter != null && outgoingMeter.headOffsetMs != Long.MIN_VALUE
                    && TempoMatcher.startBars(outgoingTrack, outgoingMeter.headOffsetMs,
                    plan.outgoing.bpm, plan.outgoing.downbeatMs,
                    djIncomingStartPositionMs, plan.incoming.bpm, plan.incoming.downbeatMs,
                    plan.prerollMs + Math.round(plan.bars * plan.barMs / 4),
                    tempoCrossfade, METER_ENABLED);
            Logger.printInfo(() -> "AutoMix: DJ mix started, bars locked=" + locked);
            return;
        }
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
        if (outgoingMeter.songPositionMs() < 0) return "the song position is unknown";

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
        // The incoming song starts from its beginning.
        final boolean started = TempoMatcher.start(outgoingTrack, outgoingMeter.headOffsetMs, outBpm, outBeatMs,
                0, inLearned.bpm, inLearned.beatOffsetMs, tempoCrossfade, METER_ENABLED);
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
        // Analysis ahead of time can store the features after the first look.
        if (!videoId.equals(cachedVideoId) || cachedFeatures == null || !cachedFeatures.decoded) {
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
        final Meter current = newestMeter;
        if (current != null) current.onPlayerPosition(positionMs);

        final long remaining = durationMs - positionMs;
        if (remaining <= 0) return 0;
        final long userFade = Settings.CROSSFADE_DURATION.get().milliseconds;

        final SongFeatures learned = learnedFeatures(videoId, durationMs);

        // A planned DJ transition decides alone.
        if (DJ_ENABLED && remaining <= DJ_PLAN_WINDOW_MS) {
            final DjPlan plan = planDjTransition(videoId, learned, positionMs, durationMs);
            if (plan != null) {
                if (positionMs < plan.triggerAtMs) return 0;
                djPlanArmed = true;
                final long total = plan.totalMs();
                smartFadeMs = total;
                smartFadeSetAtMs = SystemClock.uptimeMillis();
                final String message = "AutoMix: DJ mix, " + plan;
                Logger.printInfo(() -> message);
                if (METER_ENABLED) Utils.showToastShort(message);
                return total;
            }
        }

        final String reason;
        final long fade;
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
     * Plans the transition to the next song of the queue, once per pair of songs.
     */
    @Nullable
    private static DjPlan planDjTransition(String videoId, @Nullable SongFeatures current,
                                           long positionMs, long durationMs) {
        final String nextId = QueuePreAnalyzer.nextVideoId(videoId);
        if (nextId == null) return null;
        final String key = videoId + ">" + nextId;
        final SongFeatures next = FeatureCache.get(nextId);
        // Planned again once the next song is analyzed.
        final String planKey = key + (next != null && next.decoded ? "+" : "-") + (current != null && current.decoded ? "+" : "-");
        if (planKey.equals(djPlanKey)) return djPlan;
        djPlanKey = planKey;

        final String[] reason = new String[1];
        final DjPlan plan = DjPlan.plan(videoId, current, nextId, next, positionMs, durationMs,
                DJ_LOAD_LEAD_MS, reason);
        djPlan = plan;
        djPlanArmed = false;
        if (plan == null) {
            Logger.printInfo(() -> "AutoMix: no DJ mix, " + reason[0]);
        } else {
            Logger.printInfo(() -> "AutoMix: planned DJ mix " + plan + ", trigger at " + plan.triggerAtMs + "ms");
        }
        return plan;
    }

    /**
     * Called by Crossfade before it skips its outgoing fade-out to the time the next song loads.
     */
    public static boolean isDjPlanArmed() {
        return djPlanArmed && djPlan != null;
    }

    /**
     * Called by Crossfade when the next song is ready to play.
     *
     * @return How long to hold it, so its first downbeat lands on the planned phrase,
     * or -1 to start right away.
     */
    public static long prepareDjStart(long incomingPositionMs) {
        final DjPlan plan = djPlan;
        if (!djPlanArmed || plan == null) return -1;

        String failure = null;
        final AudioTrack outgoingTrack = crossfadeOutgoingTrack;
        final Meter outgoingMeter = outgoingTrack == null ? null : meters.get(outgoingTrack);
        if (!plan.incomingVideoId.equals(VideoInformation.getVideoId())) {
            failure = "another song loaded";
        } else if (outgoingMeter == null || outgoingMeter.songPositionMs() < 0) {
            failure = "the song position is unknown";
        }
        if (failure != null) {
            djPlanArmed = false;
            djPlan = null;
            final String message = "AutoMix: DJ mix dropped, " + failure;
            Logger.printInfo(() -> message);
            return -1;
        }

        final long outgoingPositionMs = outgoingMeter.songPositionMs();
        djIncomingStartPositionMs = incomingPositionMs;
        final long delay = plan.startDelayMs(outgoingPositionMs, incomingPositionMs);
        Logger.printInfo(() -> "AutoMix: holding the next song " + delay + "ms, outgoing at "
                + outgoingPositionMs + "ms, mix point " + plan.mixPointMs + "ms");
        return delay;
    }

    /**
     * Called by Crossfade for the volume of the incoming player.
     *
     * @return The volume of the planned DJ mix, or NaN for the Crossfade curve.
     */
    public static float getDjIncomingVolume() {
        final DjPlan plan = djPlan;
        if (!djPlanArmed || plan == null || djStartMs == 0) return Float.NaN;
        return plan.incomingVolume(plan.progress(SystemClock.uptimeMillis() - djStartMs));
    }

    /**
     * Called by Crossfade for the volume of the outgoing player.
     *
     * @return The volume of the planned DJ mix, or NaN for the Crossfade curve.
     */
    public static float getDjOutgoingVolume() {
        final DjPlan plan = djPlan;
        if (!djPlanArmed || plan == null || djStartMs == 0) return Float.NaN;
        return plan.outgoingVolume(plan.progress(SystemClock.uptimeMillis() - djStartMs));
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
        djPlan = null;
        djPlanKey = null;
        djPlanArmed = false;
        djStartMs = 0;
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
        EqWriter writer = bassSwapWriters.get(track);
        return writer != null && writer.hasPending();
    }

    /**
     * Writes the audio with the bass of the track lowered for the part of the crossfade it is in.
     * Called instead of {@code AudioTrack.write} and behaves the same: the buffer position
     * advances by the bytes written.
     */
    public static int writeWithBassSwap(AudioTrack track, ByteBuffer buffer, int sizeInBytes, int writeMode) {
        try {
            EqWriter writer = bassSwapWriters.get(track);
            if (writer == null) {
                if (bassSwapWriters.size() >= 4) bassSwapWriters.clear();
                writer = new EqWriter(track);
                bassSwapWriters.put(track, writer);
            }
            return writer.write(buffer, sizeInBytes, writeMode, eqGainsDb(track));
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix bass swap failure", ex);
            return track.write(buffer, sizeInBytes, writeMode);
        }
    }

    private static final double[] FLAT = {0, 0, 0};

    /**
     * Low, mid and high gain for the track: the schedule of a DJ mix, the bass swap of a
     * crossfade, or flat.
     */
    private static double[] eqGainsDb(AudioTrack track) {
        final AudioTrack outgoing = crossfadeOutgoingTrack;
        if (outgoing == null) return FLAT;
        if (SystemClock.uptimeMillis() - crossfadeLoadMs > BASS_SWAP_EXPIRY_MS + djHoldAllowanceMs()) {
            crossfadeOutgoingTrack = null;
            return FLAT;
        }

        final DjPlan plan = djPlan;
        if (djPlanArmed && plan != null) {
            final long start = djStartMs;
            // Held before its start: the incoming song is silent, the outgoing plays on.
            final double progress = start == 0 ? -1 : plan.progress(SystemClock.uptimeMillis() - start);
            return plan.eqGainsDb(track == outgoing, progress);
        }
        return new double[]{bassGainDb(track, outgoing), 0, 0};
    }

    /**
     * A DJ mix holds the next song before it starts and blends for up to 40 seconds.
     */
    private static long djHoldAllowanceMs() {
        final DjPlan plan = djPlan;
        return djPlanArmed && plan != null ? plan.totalMs() + DJ_LOAD_LEAD_MS : 0;
    }

    /**
     * Gain of the low shelf for the track in a crossfade without a DJ plan.
     */
    private static double bassGainDb(AudioTrack track, AudioTrack outgoing) {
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
     * Filters the audio of one AudioTrack through the three band EQ and writes the filtered copy.
     * Only used on that track's playback thread.
     * <p>
     * The audio sink writes without blocking and passes the unwritten rest of the same buffer
     * again, so the filtered copy of that rest is kept and written then. Filtering it a second
     * time would run the filter state over the same samples twice.
     */
    private static final class EqWriter {
        final AudioTrack track;
        final int encoding;
        final int channels;
        final boolean supported;
        final ThreeBandEq eq;

        ByteBuffer filtered = ByteBuffer.allocateDirect(0);
        ByteBuffer pendingSource;
        int pendingSourcePosition = -1;

        EqWriter(AudioTrack track) {
            this.track = track;
            this.encoding = track.getAudioFormat();
            this.channels = Math.max(1, track.getChannelCount());
            this.supported = PcmFeed.isSupported(encoding);
            this.eq = new ThreeBandEq(track.getSampleRate(), channels);
        }

        boolean hasPending() {
            return pendingSource != null && filtered.hasRemaining();
        }

        int write(ByteBuffer buffer, int sizeInBytes, int writeMode, double[] gainsDb) {
            final int position = buffer.position();
            final boolean continuesPending = buffer == pendingSource
                    && position == pendingSourcePosition
                    && filtered.remaining() == sizeInBytes;

            if (!continuesPending) {
                eq.setGains(gainsDb);
                // Nothing to do when flat, and the filter state only matters while it changes the audio.
                if (!supported || eq.isFlat()) {
                    pendingSource = null;
                    eq.reset();
                    return track.write(buffer, sizeInBytes, writeMode);
                }
                filter(buffer, position, sizeInBytes);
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

        private void filter(ByteBuffer source, int position, int size) {
            if (filtered.capacity() < size) {
                filtered = ByteBuffer.allocateDirect(size).order(source.order());
            }
            filtered.clear();
            filtered.order(source.order());

            final boolean pcm16 = encoding == AudioFormat.ENCODING_PCM_16BIT;
            final int bytesPerSample = pcm16 ? 2 : 4;
            final int end = position + size - (size % (bytesPerSample * channels));
            int channel = 0;
            for (int i = position; i < end; i += bytesPerSample) {
                final double x = pcm16 ? source.getShort(i) / 32768.0 : source.getFloat(i);
                final double y = eq.process(x, channel);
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
    private static final class Meter implements PcmFeed.BlockListener {
        final AudioTrack track;
        final int encoding;
        final boolean supported;
        final PcmFeed feed;

        /**
         * The song this track plays. Replaced when the next song continues in the same track.
         */
        volatile SongAnalysis song;
        volatile long lastWriteMs;
        /**
         * Song position minus the playback head of this track, measured from the player position
         * while this track plays the current song. A seek (SponsorBlock skips segments) flushes or
         * recreates the track, which is noticed as a jump and measured again.
         * Long.MIN_VALUE until measured.
         */
        volatile long headOffsetMs = Long.MIN_VALUE;
        private int offsetSamples;

        long headMs() {
            return (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000 / Math.max(1, feed.sampleRate);
        }

        /**
         * Main thread.
         */
        void onPlayerPosition(long positionMs) {
            final long offset = positionMs - headMs();
            final long current = headOffsetMs;
            if (current == Long.MIN_VALUE || Math.abs(offset - current) > 400) {
                if (current != Long.MIN_VALUE) {
                    Logger.printInfo(() -> "AutoMix: song position of track @"
                            + Integer.toHexString(System.identityHashCode(track)) + " moved by "
                            + (offset - current) + "ms, seeked");
                }
                headOffsetMs = offset;
                offsetSamples = 1;
                return;
            }
            // The player position is extrapolated between timestamps, so it jitters by a few ms.
            if (offsetSamples < 20) offsetSamples++;
            headOffsetMs = current + (offset - current) / offsetSamples;
        }

        /**
         * @return Song position of the audio playing now, or -1 if unknown.
         */
        long songPositionMs() {
            final long offset = headOffsetMs;
            return offset == Long.MIN_VALUE ? -1 : headMs() + offset;
        }

        long reportBlocks;
        double reportPowerSum;
        @Nullable
        SongAnalysis reportSong;

        Meter(AudioTrack track, SongAnalysis song) {
            this.track = track;
            this.song = song;
            this.encoding = track.getAudioFormat();
            this.supported = PcmFeed.isSupported(encoding);
            this.feed = new PcmFeed(track.getSampleRate(), track.getChannelCount());
            this.lastWriteMs = SystemClock.uptimeMillis();
        }

        void announce() {
            final String message = String.format(Locale.US,
                    "AutoMix: %s %d Hz %dch, session %d%s",
                    encodingName(encoding), feed.sampleRate, feed.channels, track.getAudioSessionId(),
                    supported ? "" : " - not analyzable");
            Logger.printInfo(() -> message);
            // Called on the playback thread.
            if (METER_ENABLED) Utils.runOnMainThread(() -> Utils.showToastShort(message));
        }

        void accept(ByteBuffer audio) {
            lastWriteMs = SystemClock.uptimeMillis();
            if (!supported) return;

            final SongAnalysis analysis = song;
            reportSong = analysis;
            feed.feed(audio, encoding, analysis, METER_ENABLED ? this : null);
        }

        @Override
        public void onBlock(double power) {
            reportPowerSum += power;
            if (++reportBlocks * BLOCK_MS >= METER_REPORT_MS) report();
        }

        private void report() {
            final SongAnalysis analysis = reportSong;
            if (analysis == null) return;
            final double rmsDb = toDb(reportPowerSum / reportBlocks);
            final double peakDb = 20.0 * Math.log10(Math.max(feed.peak, 1e-9));
            final long headMs = (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000 / feed.sampleRate;
            final boolean current = this == newestMeter;

            Logger.printInfo(() -> String.format(Locale.US,
                    "AutoMix meter: track=@%x head=%dms rms=%.1f peak=%.1f%s | %s song=%.1f now=%.1f quiet=%dms silent=%dms",
                    System.identityHashCode(track), headMs, rmsDb, peakDb,
                    rmsDb < SILENCE_DBFS ? " SILENCE" : "",
                    current ? "current" : "outgoing",
                    analysis.bodyDb, analysis.recentDb, analysis.quietMs, analysis.silenceMs));

            reportBlocks = 0;
            reportPowerSum = 0;
            feed.peak = 0;
        }
    }
}
