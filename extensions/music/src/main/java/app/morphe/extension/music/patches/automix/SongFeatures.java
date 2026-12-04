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
 * 0 means unknown unless noted.
 */
public final class SongFeatures {
    private static final String FORMAT_VERSION = "2";
    private static final String[] PITCH_CLASSES =
            {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};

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
     * Position of a beat of the beat grid, below one beat period.
     */
    public final long beatOffsetMs;
    /**
     * How clearly the tempo stood out, 0 to 1.
     */
    public final double bpmConfidence;
    /**
     * Position of the first downbeat of the song, the first beat of its first bar. -1 if unknown.
     */
    public final long downbeatMs;
    /**
     * Where the song first reaches its own loudness, the end of a quiet intro. -1 if unknown.
     */
    public final long introEndMs;
    /**
     * Pitch class of the key 0 (C) to 11, plus 12 for minor. -1 if unknown.
     */
    public final int key;
    public final double keyConfidence;
    /**
     * If learned from the decoded file, which has exact song positions. A song learned while it
     * played can be off by the audio buffer, so its beat grid is not trusted for bar alignment.
     */
    public final boolean decoded;

    public SongFeatures(long savedAtSec, long durationMs, long soundStartMs, long soundEndMs,
                        long outroStartMs, double bpm, long beatOffsetMs, double bpmConfidence,
                        long downbeatMs, long introEndMs, int key, double keyConfidence, boolean decoded) {
        this.savedAtSec = savedAtSec;
        this.durationMs = durationMs;
        this.soundStartMs = soundStartMs;
        this.soundEndMs = soundEndMs;
        this.outroStartMs = outroStartMs;
        this.bpm = bpm;
        this.beatOffsetMs = beatOffsetMs;
        this.bpmConfidence = bpmConfidence;
        this.downbeatMs = downbeatMs;
        this.introEndMs = introEndMs;
        this.key = key;
        this.keyConfidence = keyConfidence;
        this.decoded = decoded;
    }

    /**
     * Keeps what this analysis could not observe, or observed less exactly, from the older
     * analysis of the same song.
     */
    public SongFeatures mergedWith(@Nullable SongFeatures older) {
        if (older == null || Math.abs(older.durationMs - durationMs) > 2000) return this;

        // The timeline of a decoded analysis is exact, a played one can be off by the buffer.
        final boolean keepOlderGrid = older.decoded && !decoded;
        final boolean keepTempo = keepOlderGrid || bpm <= 0
                || (older.decoded == decoded && older.bpmConfidence > bpmConfidence && older.bpm > 0);
        return new SongFeatures(
                savedAtSec,
                durationMs,
                keepOlderGrid || soundStartMs <= 0 ? older.soundStartMs : soundStartMs,
                soundEndMs > 0 && !keepOlderGrid ? soundEndMs : (older.soundEndMs > 0 ? older.soundEndMs : soundEndMs),
                outroStartMs > 0 && !keepOlderGrid ? outroStartMs : (older.outroStartMs > 0 ? older.outroStartMs : outroStartMs),
                keepTempo ? older.bpm : bpm,
                keepTempo ? older.beatOffsetMs : beatOffsetMs,
                keepTempo ? older.bpmConfidence : bpmConfidence,
                keepOlderGrid || downbeatMs < 0 ? older.downbeatMs : downbeatMs,
                keepOlderGrid || introEndMs < 0 ? older.introEndMs : introEndMs,
                key < 0 || keepOlderGrid && older.key >= 0 ? older.key : key,
                key < 0 || keepOlderGrid && older.key >= 0 ? older.keyConfidence : keyConfidence,
                decoded || older.decoded
        );
    }

    /**
     * Number of the key on the Camelot wheel, 1 to 12. Relative major and minor keys share it.
     */
    public static int camelotNumber(int key) {
        final int majorPitchClass = key >= 12 ? (key - 12 + 3) % 12 : key;
        return ((majorPitchClass * 7) % 12 + 7) % 12 + 1;
    }

    /**
     * Keys that mix without clashing: the same key, a neighbor on the circle of fifths,
     * or the relative major or minor.
     */
    public static boolean keysCompatible(int a, int b) {
        if (a < 0 || b < 0) return true;
        final int numberA = camelotNumber(a), numberB = camelotNumber(b);
        final boolean minorA = a >= 12, minorB = b >= 12;
        if (numberA == numberB) return true;
        if (minorA != minorB) return false;
        final int distance = Math.abs(numberA - numberB);
        return distance == 1 || distance == 11;
    }

    public static String keyName(int key) {
        if (key < 0) return "?";
        return PITCH_CLASSES[key % 12] + (key >= 12 ? "m" : "") + " (" + camelotNumber(key) + (key >= 12 ? "A" : "B") + ")";
    }

    String serialize() {
        return String.format(Locale.US, "%s;%d;%d;%d;%d;%d;%.2f;%d;%.3f;%d;%d;%d;%.3f;%d",
                FORMAT_VERSION, savedAtSec, durationMs, soundStartMs, soundEndMs,
                outroStartMs, bpm, beatOffsetMs, bpmConfidence,
                downbeatMs, introEndMs, key, keyConfidence, decoded ? 1 : 0);
    }

    @Nullable
    static SongFeatures deserialize(@Nullable String value) {
        if (value == null) return null;
        try {
            String[] parts = value.split(";");
            final boolean v1 = parts.length == 9 && "1".equals(parts[0]);
            final boolean v2 = parts.length == 14 && FORMAT_VERSION.equals(parts[0]);
            if (!v1 && !v2) return null;
            return new SongFeatures(
                    Long.parseLong(parts[1]),
                    Long.parseLong(parts[2]),
                    Long.parseLong(parts[3]),
                    Long.parseLong(parts[4]),
                    Long.parseLong(parts[5]),
                    Double.parseDouble(parts[6]),
                    Long.parseLong(parts[7]),
                    Double.parseDouble(parts[8]),
                    v2 ? Long.parseLong(parts[9]) : -1,
                    v2 ? Long.parseLong(parts[10]) : -1,
                    v2 ? Integer.parseInt(parts[11]) : -1,
                    v2 ? Double.parseDouble(parts[12]) : 0,
                    v2 && "1".equals(parts[13])
            );
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.US,
                "dur=%.1fs start=%.1fs end=%s outro=%s intro=%s bpm=%.1f (conf %.2f) downbeat=%s key=%s%s",
                durationMs / 1000.0, soundStartMs / 1000.0,
                soundEndMs > 0 ? String.format(Locale.US, "%.1fs", soundEndMs / 1000.0) : "?",
                outroStartMs > 0 ? String.format(Locale.US, "%.1fs", outroStartMs / 1000.0) : "none",
                introEndMs >= 0 ? String.format(Locale.US, "%.1fs", introEndMs / 1000.0) : "?",
                bpm, bpmConfidence,
                downbeatMs >= 0 ? downbeatMs + "ms" : "?",
                keyName(key),
                decoded ? " [decoded]" : "");
    }
}
