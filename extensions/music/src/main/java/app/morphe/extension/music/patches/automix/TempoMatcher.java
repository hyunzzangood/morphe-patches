/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.util.Locale;

import app.morphe.extension.shared.Logger;

/**
 * Matches the tempo of the incoming track of a crossfade to the outgoing one and pulls their
 * beats into phase.
 * <p>
 * The speed is set on the incoming AudioTrack itself, with the pitch kept. The AudioTrack counts
 * the frames of the song it plays, so the player position stays right. Both tracks started at
 * the beginning of their song, so their playback head is their song position, and the beat phase
 * of each follows from its tempo and beat offset. The phase difference nudges the incoming speed,
 * a phase-locked loop that also absorbs the start latency of the incoming player.
 * After the crossfade the speed returns to normal over a few seconds.
 */
public final class TempoMatcher {

    /**
     * Supplies the state of the crossfade. Called on the main thread.
     */
    public interface Crossfade {
        @Nullable
        AudioTrack incomingTrack();

        boolean isRunning();
    }

    /**
     * More stretch than this sounds unnatural, such songs only crossfade.
     */
    public static final double MAX_STRETCH = 0.08;
    public static final double MIN_CONFIDENCE = 0.2;
    /**
     * Speed change per beat of phase difference, and the limit of that change.
     */
    private static final double PHASE_GAIN = 0.25;
    private static final double MAX_NUDGE = 0.05;
    private static final double CATCH_UP_NUDGE = 0.08;
    private static final long TICK_MS = 50;
    private static final long RESTORE_MS = 4_000;
    /**
     * A larger stretch returns to normal more slowly, about 1% of speed per 4 seconds,
     * the way a DJ rides the pitch fader back.
     */
    private static final double RESTORE_MS_PER_STRETCH = 400_000;
    private static final long MAX_RESTORE_MS = 30_000;
    private static final long MAX_RUN_MS = 150_000;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    @Nullable
    private static TempoMatcher active;

    private final AudioTrack outgoing;
    private final double outPeriodMs;
    private final double outBeatOffsetMs;
    private final double inPeriodMs;
    private final double inBeatOffsetMs;
    private final double baseSpeed;
    /**
     * 1 to lock the beats, 4 to lock whole bars, from the downbeats.
     */
    private final int beatsPerCycle;
    /**
     * Wall time from the start during which the incoming track is still mostly filtered,
     * so a stronger speed change to catch up is not heard.
     */
    private final long catchUpMs;
    private final long restoreMs;
    private final Crossfade crossfade;
    private final boolean verbose;
    private final long startedMs = SystemClock.uptimeMillis();

    @Nullable
    private AudioTrack incoming;
    private double speed = 1.0;
    private long restoreStartMs;
    private double restoreFromSpeed;
    private long lastLogMs;
    private boolean stopped;

    private final Runnable tick = this::tick;

    private TempoMatcher(AudioTrack outgoing, double outPeriodMs, double outBeatOffsetMs,
                         double inPeriodMs, double inBeatOffsetMs, double baseSpeed,
                         int beatsPerCycle, long catchUpMs, Crossfade crossfade, boolean verbose) {
        this.outgoing = outgoing;
        this.beatsPerCycle = beatsPerCycle;
        this.catchUpMs = catchUpMs;
        this.restoreMs = Math.max(RESTORE_MS, Math.min(MAX_RESTORE_MS,
                Math.round(Math.abs(baseSpeed - 1) * RESTORE_MS_PER_STRETCH)));
        this.outPeriodMs = outPeriodMs;
        this.outBeatOffsetMs = outBeatOffsetMs;
        this.inPeriodMs = inPeriodMs;
        this.inBeatOffsetMs = inBeatOffsetMs;
        this.baseSpeed = baseSpeed;
        this.crossfade = crossfade;
        this.verbose = verbose;
    }

    /**
     * The speed that plays the incoming beats at the outgoing tempo, counting a half or double
     * tempo as the same, or 0 if the tempos are too far apart.
     *
     * @param multiple Receives how many outgoing beats one incoming beat spans.
     */
    public static double baseSpeed(double outBpm, double inBpm, double[] multiple) {
        double best = 0;
        for (double m : new double[]{1, 2, 0.5}) {
            final double speed = outBpm / (inBpm * m);
            if (best == 0 || Math.abs(speed - 1) < Math.abs(best - 1)) {
                best = speed;
                multiple[0] = m;
            }
        }
        return Math.abs(best - 1) <= MAX_STRETCH ? best : 0;
    }

    /**
     * Main thread. Starts matching for a crossfade that just started.
     *
     * @return If the tempos are close enough to match.
     */
    /**
     * The tracks count from where they started or were last seeked to, so each has a head
     * offset: its song position is its playback head plus the offset. Folded into the beat
     * offsets, since the phase only depends on their difference.
     *
     * @param outHeadOffsetMs Song position of the outgoing track at its playback head 0.
     * @param inHeadOffsetMs  Song position the incoming track started from.
     */
    public static boolean start(AudioTrack outgoing, long outHeadOffsetMs, double outBpm, double outBeatOffsetMs,
                                long inHeadOffsetMs, double inBpm, double inBeatOffsetMs,
                                Crossfade crossfade, boolean verbose) {
        stop();
        final double[] multiple = new double[1];
        final double speed = baseSpeed(outBpm, inBpm, multiple);
        if (speed == 0) return false;

        active = new TempoMatcher(outgoing,
                60_000.0 / outBpm * multiple[0], outBeatOffsetMs - outHeadOffsetMs,
                60_000.0 / inBpm, inBeatOffsetMs - inHeadOffsetMs,
                speed, 1, 0, crossfade, verbose);
        handler.post(active.tick);
        return true;
    }

    /**
     * Main thread. Starts matching that locks whole bars, for songs whose downbeats are known.
     * With a half or double tempo, two bars of the slower song lock against one of the other.
     * <p>
     * The phases are compared in song time, so a speed the outgoing track rides to does not
     * change them, only the speed the incoming track needs, which is given.
     *
     * @param multiple  Outgoing beats per incoming beat: 1, 2 or 0.5.
     * @param speed     Incoming speed that matches the outgoing tempo at its current speed.
     * @param catchUpMs How long after the start a stronger speed change is allowed.
     */
    public static void startBars(AudioTrack outgoing, long outHeadOffsetMs, double outBpm, double outDownbeatMs,
                                 long inHeadOffsetMs, double inBpm, double inDownbeatMs,
                                 double multiple, double speed, long catchUpMs,
                                 Crossfade crossfade, boolean verbose) {
        stop();
        final double outBars = Math.max(1, multiple);
        final double inBars = Math.max(1, 1 / multiple);
        active = new TempoMatcher(outgoing,
                outBars * 4 * 60_000.0 / outBpm, outDownbeatMs - outHeadOffsetMs,
                inBars * 4 * 60_000.0 / inBpm, inDownbeatMs - inHeadOffsetMs,
                speed, 4, catchUpMs, crossfade, verbose);
        handler.post(active.tick);
    }

    /**
     * Main thread. Restores the speed of a running match right away.
     */
    public static void stop() {
        final TempoMatcher matcher = active;
        if (matcher == null) return;
        matcher.finish();
    }

    private void finish() {
        stopped = true;
        handler.removeCallbacks(tick);
        if (incoming != null && speed != 1.0) setSpeed(incoming, 1.0);
        if (active == this) active = null;
    }

    private static double positionMs(AudioTrack track) {
        return (track.getPlaybackHeadPosition() & 0xFFFFFFFFL) * 1000.0 / track.getSampleRate();
    }

    /**
     * Phase in beats, 0 to 1.
     */
    private static double phase(double positionMs, double beatOffsetMs, double periodMs) {
        final double beats = (positionMs - beatOffsetMs) / periodMs;
        return beats - Math.floor(beats);
    }

    private void tick() {
        if (stopped) return;
        try {
            final long now = SystemClock.uptimeMillis();
            if (now - startedMs > MAX_RUN_MS) {
                finish();
                return;
            }

            if (incoming == null) {
                final AudioTrack track = crossfade.incomingTrack();
                if (track != null && track != outgoing) incoming = track;
            }
            final AudioTrack in = incoming;
            if (in == null) {
                if (!crossfade.isRunning()) {
                    finish();
                    return;
                }
                handler.postDelayed(tick, TICK_MS);
                return;
            }

            double outPositionMs = -1;
            if (restoreStartMs == 0) {
                try {
                    outPositionMs = positionMs(outgoing);
                } catch (IllegalStateException released) {
                    outPositionMs = -1;
                }
            }
            if (restoreStartMs == 0 && (!crossfade.isRunning() || outPositionMs < 0)) {
                restoreStartMs = now;
                restoreFromSpeed = speed;
            }

            final double target;
            double error = 0;
            if (restoreStartMs != 0) {
                final double t = Math.min(1, (now - restoreStartMs) / (double) restoreMs);
                target = restoreFromSpeed + (1.0 - restoreFromSpeed) * t;
                if (t >= 1) {
                    setSpeed(in, 1.0);
                    speed = 1.0;
                    finish();
                    return;
                }
            } else {
                final double outPhase = phase(outPositionMs, outBeatOffsetMs, outPeriodMs);
                final double inPhase = phase(positionMs(in), inBeatOffsetMs, inPeriodMs);
                error = outPhase - inPhase;
                if (error > 0.5) error -= 1;
                if (error < -0.5) error += 1;
                // A positive error means the incoming beat comes late, so it speeds up.
                final double maxNudge = now - startedMs < catchUpMs ? CATCH_UP_NUDGE : MAX_NUDGE;
                target = baseSpeed * (1 + Math.max(-maxNudge,
                        Math.min(maxNudge, PHASE_GAIN * error * beatsPerCycle)));
            }

            if (Math.abs(target - speed) >= 0.0005) {
                setSpeed(in, target);
                speed = target;
            }

            if (verbose && now - lastLogMs >= 1000) {
                lastLogMs = now;
                final double loggedError = error;
                Logger.printInfo(() -> String.format(Locale.US,
                        "AutoMix tempo: speed=%.3f (base %.3f) phase error=%.2f beats%s",
                        speed, baseSpeed, loggedError * beatsPerCycle,restoreStartMs != 0 ? " restoring" : ""));
            }
            handler.postDelayed(tick, TICK_MS);
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix tempo failure", ex);
            finish();
        }
    }

    private static void setSpeed(AudioTrack track, double speed) {
        try {
            track.setPlaybackParams(new PlaybackParams()
                    .allowDefaults()
                    .setSpeed((float) speed)
                    .setPitch(1.0f));
        } catch (Exception ex) {
            // Released, or the device does not support it.
            Logger.printInfo(() -> "AutoMix: could not set the speed", ex);
        }
    }
}
