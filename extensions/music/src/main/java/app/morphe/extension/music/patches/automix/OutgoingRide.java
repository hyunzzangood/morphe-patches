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
 * Rides the tempo and bends the pitch of the outgoing song toward the incoming one before a
 * planned mix, the way a DJ moves the pitch fader over the last phrases. The speed and pitch
 * follow the song position, so a seek back undoes them and the plan stays exact.
 * Main thread only.
 */
public final class OutgoingRide {

    /**
     * Song position of the audio playing on the track, or -1 if unknown.
     */
    public interface Position {
        long songPositionMs();

        /**
         * If the track still plays the song of the plan.
         */
        boolean isPlaying();
    }

    private static final long TICK_MS = 40;
    private static final long MAX_RUN_MS = 5 * 60_000;
    private static final long RESTORE_MS = 3_000;

    private static final Handler handler = new Handler(Looper.getMainLooper());
    @Nullable
    private static OutgoingRide active;

    private final DjPlan plan;
    private final AudioTrack track;
    private final Position position;
    private final boolean verbose;
    private final long startedMs = SystemClock.uptimeMillis();
    private double speed = 1;
    private double pitch = 1;
    private long restoreStartMs;
    private double restoreFromSpeed, restoreFromPitch;
    private long lastLogMs;
    private boolean stopped;
    private final Runnable tick = this::tick;

    private OutgoingRide(DjPlan plan, AudioTrack track, Position position, boolean verbose) {
        this.plan = plan;
        this.track = track;
        this.position = position;
        this.verbose = verbose;
    }

    /**
     * Starts riding toward a plan. A ride of another plan is restored first.
     */
    public static void start(DjPlan plan, AudioTrack track, Position position, boolean verbose) {
        final OutgoingRide current = active;
        if (current != null) {
            if (current.plan == plan) return;
            current.finish(true);
        }
        if (!plan.rides()) return;
        active = new OutgoingRide(plan, track, position, verbose);
        handler.post(active.tick);
    }

    /**
     * Returns the outgoing song to its speed and pitch, gradually if it already moved.
     */
    public static void cancel(boolean immediately) {
        final OutgoingRide current = active;
        if (current == null) return;
        if (immediately || current.speed == 1 && current.pitch == 1) {
            current.finish(true);
        } else if (current.restoreStartMs == 0) {
            current.restoreStartMs = SystemClock.uptimeMillis();
            current.restoreFromSpeed = current.speed;
            current.restoreFromPitch = current.pitch;
        }
    }

    /**
     * If a ride of this plan runs, so the plan's timing holds.
     */
    public static boolean isRiding(DjPlan plan) {
        final OutgoingRide current = active;
        return current != null && current.plan == plan && !current.stopped;
    }

    private void finish(boolean restore) {
        stopped = true;
        handler.removeCallbacks(tick);
        if (restore && (speed != 1 || pitch != 1)) apply(1, 1);
        if (active == this) active = null;
    }

    private void tick() {
        if (stopped) return;
        try {
            final long now = SystemClock.uptimeMillis();
            if (now - startedMs > MAX_RUN_MS || !position.isPlaying()) {
                // The track ended or plays another song now.
                finish(false);
                return;
            }

            double targetSpeed, targetPitch;
            if (restoreStartMs != 0) {
                final double t = Math.min(1, (now - restoreStartMs) / (double) RESTORE_MS);
                targetSpeed = restoreFromSpeed + (1 - restoreFromSpeed) * t;
                targetPitch = restoreFromPitch + (1 - restoreFromPitch) * t;
                if (t >= 1) {
                    apply(1, 1);
                    finish(false);
                    return;
                }
            } else {
                final long songPosition = position.songPositionMs();
                if (songPosition < 0) {
                    handler.postDelayed(tick, TICK_MS);
                    return;
                }
                targetSpeed = plan.outgoingSpeedAt(songPosition);
                targetPitch = plan.outgoingPitchAt(songPosition);
            }
            if (Math.abs(targetSpeed - speed) >= 0.0005 || Math.abs(targetPitch - pitch) >= 0.0005) {
                apply(targetSpeed, targetPitch);
            }
            if (verbose && now - lastLogMs >= 2000 && (speed != 1 || pitch != 1)) {
                lastLogMs = now;
                Logger.printInfo(() -> String.format(Locale.US,
                        "AutoMix ride: outgoing speed=%.3f pitch=%.3f%s", speed, pitch,
                        restoreStartMs != 0 ? " restoring" : ""));
            }
            handler.postDelayed(tick, TICK_MS);
        } catch (IllegalStateException released) {
            // The outgoing track was released at the end of the crossfade.
            finish(false);
        } catch (Exception ex) {
            Logger.printInfo(() -> "AutoMix ride failure", ex);
            finish(false);
        }
    }

    private void apply(double newSpeed, double newPitch) {
        try {
            track.setPlaybackParams(new PlaybackParams()
                    .allowDefaults()
                    .setSpeed((float) newSpeed)
                    .setPitch((float) newPitch));
            speed = newSpeed;
            pitch = newPitch;
        } catch (Exception ex) {
            // Released, or the device does not support it.
            Logger.printInfo(() -> "AutoMix: could not ride the outgoing song", ex);
            finish(false);
        }
    }
}
