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
    private static final String FORMAT_VERSION = "3";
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
    /**
     * Mean loudness of the non-silent audio in dBFS, NaN if unknown.
     */
    public final double loudnessDb;
    /**
     * One bit per second of the song, set where a voice sings. Null if unknown.
     */
    @Nullable
    public final byte[] vocals;

    public SongFeatures(long savedAtSec, long durationMs, long soundStartMs, long soundEndMs,
                        long outroStartMs, double bpm, long beatOffsetMs, double bpmConfidence,
                        long downbeatMs, long introEndMs, int key, double keyConfidence, boolean decoded) {
        this(savedAtSec, durationMs, soundStartMs, soundEndMs, outroStartMs, bpm, beatOffsetMs, bpmConfidence,
                downbeatMs, introEndMs, key, keyConfidence, decoded, Double.NaN, null);
    }

    public SongFeatures(long savedAtSec, long durationMs, long soundStartMs, long soundEndMs,
                        long outroStartMs, double bpm, long beatOffsetMs, double bpmConfidence,
                        long downbeatMs, long introEndMs, int key, double keyConfidence, boolean decoded,
                        double loudnessDb, @Nullable byte[] vocals) {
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
        this.loudnessDb = loudnessDb;
        this.vocals = vocals;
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
                decoded || older.decoded,
                Double.isNaN(loudnessDb) || keepOlderGrid && !Double.isNaN(older.loudnessDb) ? older.loudnessDb : loudnessDb,
                vocals == null || keepOlderGrid && older.vocals != null ? older.vocals : vocals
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

    /**
     * The key moved by a number of semitones.
     */
    public static int transpose(int key, int semitones) {
        if (key < 0) return key;
        final int pitchClass = (((key % 12) + semitones) % 12 + 12) % 12;
        return pitchClass + (key >= 12 ? 12 : 0);
    }

    /**
     * How energetic the song feels, for comparing two songs: its loudness, raised for a fast
     * tempo and lowered for a song without a clear beat. NaN if the loudness is unknown.
     */
    public double energy() {
        if (Double.isNaN(loudnessDb)) return Double.NaN;
        double energy = loudnessDb;
        if (bpm > 0) energy += 4 * Math.log(bpm / 120.0) / Math.log(2);
        if (bpmConfidence < TempoMatcher.MIN_CONFIDENCE) energy -= 3;
        return energy;
    }

    public boolean knowsVocals() {
        return vocals != null;
    }

    private boolean vocalSecond(int second) {
        final byte[] bits = vocals;
        if (bits == null || second < 0 || second >= bits.length * 8) return false;
        return (bits[second >> 3] & (1 << (second & 7))) != 0;
    }

    /**
     * If a voice sings anywhere between the two song positions. False if unknown.
     */
    public boolean vocalIn(long fromMs, long toMs) {
        if (vocals == null) return false;
        for (long second = Math.max(0, fromMs / 1000); second * 1000 < toMs; second++) {
            if (vocalSecond((int) second)) return true;
        }
        return false;
    }

    /**
     * Song position of the first second with a voice at or after a position, or -1 if none or unknown.
     */
    public long firstVocalFrom(long fromMs) {
        final byte[] bits = vocals;
        if (bits == null) return -1;
        for (int second = (int) Math.max(0, fromMs / 1000); second < bits.length * 8; second++) {
            if (vocalSecond(second)) return Math.max(fromMs, second * 1000L);
        }
        return -1;
    }

    /**
     * Song position where the last voice of the song ends, or -1 if none or unknown.
     */
    public long lastVocalEnd() {
        final byte[] bits = vocals;
        if (bits == null) return -1;
        for (int second = bits.length * 8 - 1; second >= 0; second--) {
            if (vocalSecond(second)) return (second + 1) * 1000L;
        }
        return -1;
    }

    /**
     * Vocal sections as text, for the log.
     */
    public String vocalSections() {
        final byte[] bits = vocals;
        if (bits == null) return "unknown";
        final StringBuilder text = new StringBuilder();
        int start = -1;
        for (int second = 0; second <= bits.length * 8; second++) {
            final boolean on = second < bits.length * 8 && vocalSecond(second);
            if (on && start < 0) start = second;
            if (!on && start >= 0) {
                if (text.length() > 0) text.append(',');
                text.append(start).append('-').append(second).append('s');
                start = -1;
            }
        }
        return text.length() == 0 ? "none" : text.toString();
    }

    private static String vocalsToHex(@Nullable byte[] bits) {
        if (bits == null) return "-";
        if (bits.length == 0) return "0";
        final StringBuilder hex = new StringBuilder(bits.length * 2);
        for (byte b : bits) hex.append(String.format(Locale.US, "%02x", b & 0xff));
        return hex.toString();
    }

    @Nullable
    private static byte[] vocalsFromHex(String hex) {
        if (hex.equals("-")) return null;
        if (hex.equals("0")) return new byte[0];
        final byte[] bits = new byte[hex.length() / 2];
        for (int i = 0; i < bits.length; i++) {
            bits[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
        }
        return bits;
    }

    public static String keyName(int key) {
        if (key < 0) return "?";
        return PITCH_CLASSES[key % 12] + (key >= 12 ? "m" : "") + " (" + camelotNumber(key) + (key >= 12 ? "A" : "B") + ")";
    }

    String serialize() {
        return String.format(Locale.US, "%s;%d;%d;%d;%d;%d;%.2f;%d;%.3f;%d;%d;%d;%.3f;%d;%.2f;%s",
                FORMAT_VERSION, savedAtSec, durationMs, soundStartMs, soundEndMs,
                outroStartMs, bpm, beatOffsetMs, bpmConfidence,
                downbeatMs, introEndMs, key, keyConfidence, decoded ? 1 : 0,
                Double.isNaN(loudnessDb) ? -999.0 : loudnessDb, vocalsToHex(vocals));
    }

    @Nullable
    static SongFeatures deserialize(@Nullable String value) {
        if (value == null) return null;
        try {
            String[] parts = value.split(";");
            final boolean v1 = parts.length == 9 && "1".equals(parts[0]);
            final boolean v3 = parts.length == 16 && FORMAT_VERSION.equals(parts[0]);
            final boolean v2 = v3 || parts.length == 14 && "2".equals(parts[0]);
            if (!v1 && !v2) return null;
            final double loudness = v3 ? Double.parseDouble(parts[14]) : -999.0;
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
                    v2 && "1".equals(parts[13]),
                    loudness <= -998 ? Double.NaN : loudness,
                    v3 ? vocalsFromHex(parts[15]) : null
            );
        } catch (NumberFormatException | StringIndexOutOfBoundsException ex) {
            return null;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.US,
                "dur=%.1fs start=%.1fs end=%s outro=%s intro=%s bpm=%.1f (conf %.2f) downbeat=%s key=%s loud=%.1fdB vocals=%s%s",
                durationMs / 1000.0, soundStartMs / 1000.0,
                soundEndMs > 0 ? String.format(Locale.US, "%.1fs", soundEndMs / 1000.0) : "?",
                outroStartMs > 0 ? String.format(Locale.US, "%.1fs", outroStartMs / 1000.0) : "none",
                introEndMs >= 0 ? String.format(Locale.US, "%.1fs", introEndMs / 1000.0) : "?",
                bpm, bpmConfidence,
                downbeatMs >= 0 ? downbeatMs + "ms" : "?",
                keyName(key), loudnessDb, vocalSections(),
                decoded ? " [decoded]" : "");
    }
}
