/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * A transition planned the way a DJ mixes two songs, from their analysis.
 * <p>
 * The first downbeat of the incoming song lands on a phrase boundary of the outgoing song,
 * a multiple of 8 bars from its first downbeat, and the blend lasts 4, 8 or 16 bars:
 * as long as the quiet intro of the incoming song allows, and shorter when the keys clash.
 * During the blend the incoming song first comes in with only its highs, the mids and then
 * the bass are swapped on the downbeat halfway through, and the outgoing song leaves with
 * its highs last. A song that starts loud right away (a vocal on the first beat) comes in
 * whole, and the outgoing song only stays underneath it.
 */
public final class DjPlan {

    public enum Profile {
        /**
         * The incoming song has an intro to blend over.
         */
        BLEND,
        /**
         * The incoming song starts loud, so it comes in whole.
         */
        HARD
    }

    private static final double CUT_DB = -24.0;
    /**
     * Longer blends than this drag, even when the intro is long.
     */
    private static final long MAX_BLEND_MS = 40_000;

    public final String outgoingVideoId;
    public final String incomingVideoId;
    public final SongFeatures outgoing;
    public final SongFeatures incoming;
    public final double incomingSpeed;
    public final double barMs;
    public final int bars;
    /**
     * Outgoing song position at which the first downbeat of the incoming song plays.
     */
    public final long mixPointMs;
    /**
     * Wall time from the start of the incoming song to its first downbeat.
     */
    public final long prerollMs;
    /**
     * Outgoing song position at which the crossfade is triggered, so the next song has time to load.
     */
    public final long triggerAtMs;
    public final Profile profile;
    public final boolean keysCompatible;

    private DjPlan(String outgoingVideoId, String incomingVideoId, SongFeatures outgoing, SongFeatures incoming,
                   double incomingSpeed, double barMs, int bars, long mixPointMs, long prerollMs,
                   long triggerAtMs, Profile profile, boolean keysCompatible) {
        this.outgoingVideoId = outgoingVideoId;
        this.incomingVideoId = incomingVideoId;
        this.outgoing = outgoing;
        this.incoming = incoming;
        this.incomingSpeed = incomingSpeed;
        this.barMs = barMs;
        this.bars = bars;
        this.mixPointMs = mixPointMs;
        this.prerollMs = prerollMs;
        this.triggerAtMs = triggerAtMs;
        this.profile = profile;
        this.keysCompatible = keysCompatible;
    }

    private static boolean usable(@Nullable SongFeatures features) {
        return features != null && features.decoded && features.bpm > 0 && features.downbeatMs >= 0
                && features.bpmConfidence >= TempoMatcher.MIN_CONFIDENCE;
    }

    /**
     * @param positionMs   Current position of the outgoing song.
     * @param durationMs   Duration of the outgoing song as the player reports it.
     * @param loadLeadMs   Time the next song needs to load before it can start.
     * @param reasonOut    Receives why no plan was made.
     */
    @Nullable
    public static DjPlan plan(String outgoingVideoId, @Nullable SongFeatures outgoing,
                              String incomingVideoId, @Nullable SongFeatures incoming,
                              long positionMs, long durationMs, long loadLeadMs, String[] reasonOut) {
        if (!usable(outgoing)) {
            reasonOut[0] = "this song has no beat grid yet";
            return null;
        }
        if (!usable(incoming)) {
            reasonOut[0] = "next song has no beat grid yet";
            return null;
        }
        final double[] multiple = new double[1];
        final double speed = TempoMatcher.baseSpeed(outgoing.bpm, incoming.bpm, multiple);
        if (speed == 0 || multiple[0] != 1) {
            reasonOut[0] = String.format(Locale.US, "tempos too far apart (%.0f and %.0f BPM)",
                    outgoing.bpm, incoming.bpm);
            return null;
        }

        final double barMs = 4 * 60_000.0 / outgoing.bpm;
        final double incomingBarMs = 4 * 60_000.0 / incoming.bpm;
        final long prerollMs = Math.round(incoming.downbeatMs / speed);

        // The length of the quiet intro decides how long the blend can be.
        final double introBars = incoming.introEndMs > incoming.downbeatMs
                ? (incoming.introEndMs - incoming.downbeatMs) / incomingBarMs : 0;
        Profile profile = Profile.BLEND;
        int bars;
        if (introBars >= 16) {
            bars = 16;
        } else if (introBars >= 8) {
            bars = 8;
        } else if (introBars >= 4) {
            bars = 4;
        } else {
            bars = 4;
            profile = Profile.HARD;
        }
        final boolean keysCompatible = SongFeatures.keysCompatible(outgoing.key, incoming.key);
        if (!keysCompatible) bars = Math.min(bars, 8);
        while (bars > 4 && bars * barMs > MAX_BLEND_MS) bars /= 2;

        final long soundEnd = outgoing.soundEndMs > 0 ? outgoing.soundEndMs : durationMs;
        final double phraseMs = (bars >= 8 ? 8 : 4) * barMs;
        final double blendMs = bars * barMs;
        final long earliestMix = positionMs + loadLeadMs + prerollMs;

        // Phrase boundaries where the whole blend still fits before the outgoing song ends.
        // A quiet outro is where a DJ mixes out, otherwise the last phrase that fits.
        long chosen = -1;
        final long anchor = outgoing.downbeatMs;
        final long lastFitting = (long) Math.floor((soundEnd + barMs / 2 - blendMs - anchor) / phraseMs);
        for (long k = lastFitting; k >= 0; k--) {
            final long boundary = Math.round(anchor + k * phraseMs);
            if (boundary < earliestMix) break;
            chosen = boundary;
            if (outgoing.outroStartMs <= 0 || boundary <= outgoing.outroStartMs + barMs) break;
        }
        if (chosen < 0) {
            reasonOut[0] = "no phrase left to mix on";
            return null;
        }

        return new DjPlan(outgoingVideoId, incomingVideoId, outgoing, incoming, speed, barMs, bars,
                chosen, prerollMs, chosen - prerollMs - loadLeadMs, profile, keysCompatible);
    }

    /**
     * Wall time of the whole crossfade, from the start of the incoming song.
     */
    public long totalMs() {
        return prerollMs + Math.round(bars * barMs);
    }

    /**
     * How long to hold the loaded incoming song, so its first downbeat lands on the mix point.
     * A mix point that has already passed falls back to the next bar.
     *
     * @param outgoingPositionMs Song position of the outgoing song now.
     * @param incomingPositionMs Song position the incoming song will start from.
     */
    public long startDelayMs(long outgoingPositionMs, long incomingPositionMs) {
        final double untilDownbeat = (incoming.downbeatMs - incomingPositionMs) / incomingSpeed;
        double delay = (mixPointMs - outgoingPositionMs) - untilDownbeat;
        if (delay < 0) delay = ((delay % barMs) + barMs) % barMs;
        return Math.round(delay);
    }

    /**
     * Progress through the bars of the blend: 0 at the mix point, 1 at its end.
     * Negative during the preroll.
     */
    public double progress(long elapsedSinceStartMs) {
        return (elapsedSinceStartMs - prerollMs) / (bars * barMs);
    }

    private double oneBeat() {
        return 1.0 / (4 * bars);
    }

    /**
     * Gain in dB from from to to while progress goes from start to end, linear in dB.
     */
    private static double ramp(double progress, double start, double end, double from, double to) {
        if (progress <= start) return from;
        if (progress >= end) return to;
        return from + (to - from) * (progress - start) / (end - start);
    }

    /**
     * @return Low, mid and high gain in dB.
     */
    public double[] eqGainsDb(boolean isOutgoing, double progress) {
        final double beat = oneBeat();
        if (profile == Profile.HARD) {
            if (!isOutgoing) return new double[]{0, 0, 0};
            return new double[]{
                    ramp(progress, 0, beat, 0, CUT_DB),
                    ramp(progress, 0, 0.5, 0, CUT_DB),
                    ramp(progress, 0.25, 1, 0, CUT_DB)
            };
        }
        if (isOutgoing) {
            final double mid = progress < 0.5
                    ? ramp(progress, 0.5 - beat, 0.5, 0, CUT_DB / 2)
                    : ramp(progress, 0.5, 0.8, CUT_DB / 2, CUT_DB);
            return new double[]{
                    ramp(progress, 0.5, 0.5 + beat, 0, CUT_DB),
                    mid,
                    ramp(progress, 0.75, 1, 0, CUT_DB)
            };
        }
        return new double[]{
                ramp(progress, 0.5, 0.5 + beat, CUT_DB, 0),
                ramp(progress, 0.5 - beat, 0.5, CUT_DB, 0),
                ramp(progress, 0, 0.25, CUT_DB, 0)
        };
    }

    public float incomingVolume(double progress) {
        if (progress <= 0) return 0;
        final double rampEnd = profile == Profile.HARD ? oneBeat() : 0.125;
        final double t = Math.min(1, progress / rampEnd);
        return (float) (t * t * (3 - 2 * t));
    }

    public float outgoingVolume(double progress) {
        final double fadeStart = profile == Profile.HARD ? 0 : 0.75;
        if (progress <= fadeStart) return 1;
        if (progress >= 1) return 0;
        return (float) Math.cos((progress - fadeStart) / (1 - fadeStart) * Math.PI / 2);
    }

    @Override
    public String toString() {
        return String.format(Locale.US,
                "%d bars %s at %.1fs (keys %s -> %s%s, %.1f -> %.1f BPM)",
                bars, profile == Profile.HARD ? "hard start" : "blend", mixPointMs / 1000.0,
                SongFeatures.keyName(outgoing.key), SongFeatures.keyName(incoming.key),
                keysCompatible ? "" : " clash", outgoing.bpm, incoming.bpm);
    }
}
