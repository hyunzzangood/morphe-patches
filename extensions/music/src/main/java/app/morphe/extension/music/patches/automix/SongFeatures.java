/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * What AutoMix learned about one song. All times are song positions in milliseconds,
 * 0 means unknown.
 */
public final class SongFeatures {
    private static final String FORMAT_VERSION = "1";

    public final long savedAtSec;
    public final long durationMs;
    /**
     * Where the audio first rises above silence.
     */
    public final long soundStartMs;
    /**
     * Where the trailing silence starts. Unknown if the song was cut before it.
     */
    public final long soundEndMs;
    /**
     * Where the quiet ending starts, if the song has one.
     */
    public final long outroStartMs;
    public final double bpm;
    /**
     * Position of the first beat of the beat grid.
     */
    public final long beatOffsetMs;
    /**
     * How clearly the tempo stood out, 0 to 1.
     */
    public final double bpmConfidence;

    public SongFeatures(long savedAtSec, long durationMs, long soundStartMs, long soundEndMs,
                        long outroStartMs, double bpm, long beatOffsetMs, double bpmConfidence) {
        this.savedAtSec = savedAtSec;
        this.durationMs = durationMs;
        this.soundStartMs = soundStartMs;
        this.soundEndMs = soundEndMs;
        this.outroStartMs = outroStartMs;
        this.bpm = bpm;
        this.beatOffsetMs = beatOffsetMs;
        this.bpmConfidence = bpmConfidence;
    }

    /**
     * Keeps what this analysis could not observe from the older analysis of the same song.
     */
    public SongFeatures mergedWith(@Nullable SongFeatures older) {
        if (older == null || Math.abs(older.durationMs - durationMs) > 2000) return this;
        final boolean keepTempo = bpm <= 0 || (older.bpmConfidence > bpmConfidence && older.bpm > 0);
        return new SongFeatures(
                savedAtSec,
                durationMs,
                soundStartMs > 0 ? soundStartMs : older.soundStartMs,
                soundEndMs > 0 ? soundEndMs : older.soundEndMs,
                outroStartMs > 0 ? outroStartMs : older.outroStartMs,
                keepTempo ? older.bpm : bpm,
                keepTempo ? older.beatOffsetMs : beatOffsetMs,
                keepTempo ? older.bpmConfidence : bpmConfidence
        );
    }

    String serialize() {
        return String.format(Locale.US, "%s;%d;%d;%d;%d;%d;%.2f;%d;%.3f",
                FORMAT_VERSION, savedAtSec, durationMs, soundStartMs, soundEndMs,
                outroStartMs, bpm, beatOffsetMs, bpmConfidence);
    }

    @Nullable
    static SongFeatures deserialize(@Nullable String value) {
        if (value == null) return null;
        try {
            String[] parts = value.split(";");
            if (parts.length != 9 || !FORMAT_VERSION.equals(parts[0])) return null;
            return new SongFeatures(
                    Long.parseLong(parts[1]),
                    Long.parseLong(parts[2]),
                    Long.parseLong(parts[3]),
                    Long.parseLong(parts[4]),
                    Long.parseLong(parts[5]),
                    Double.parseDouble(parts[6]),
                    Long.parseLong(parts[7]),
                    Double.parseDouble(parts[8])
            );
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.US,
                "dur=%.1fs start=%.1fs end=%s outro=%s bpm=%.1f (conf %.2f) beat@%dms",
                durationMs / 1000.0, soundStartMs / 1000.0,
                soundEndMs > 0 ? String.format(Locale.US, "%.1fs", soundEndMs / 1000.0) : "?",
                outroStartMs > 0 ? String.format(Locale.US, "%.1fs", outroStartMs / 1000.0) : "none",
                bpm, bpmConfidence, beatOffsetMs);
    }
}
