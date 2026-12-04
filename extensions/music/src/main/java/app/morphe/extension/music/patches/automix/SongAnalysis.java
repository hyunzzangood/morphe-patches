/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import androidx.annotation.Nullable;

import java.util.Arrays;

/**
 * The analysis of one song as it plays.
 * <p>
 * Live values for the smart crossfade are written on the playback thread and read on the
 * main thread. The recorded envelopes are turned into {@link SongFeatures} once the song's
 * track stops playing.
 * <p>
 * Times of the analysis count the audio written to the AudioTrack. They run ahead of the
 * song position by the audio that is buffered but not played yet, which is measured once
 * as {@link #timelineOffsetMs} and subtracted when the features are computed.
 */
public final class SongAnalysis {
    public static final long BLOCK_MS = 100;
    public static final long HOP_MS = 10;
    public static final double SILENCE_DBFS = -50.0;
    public static final double OUTRO_DROP_DB = 7.0;

    private static final int RECENT_BLOCKS = 20;
    /**
     * Longer songs are not recorded further.
     */
    private static final int MAX_BLOCKS = 15 * 60 * 10;
    private static final int MAX_HOPS = 15 * 60 * 100;
    private static final long UNSET = Long.MIN_VALUE;

    /**
     * Features are only learned from at least this much audio.
     */
    private static final long MIN_LEARN_MS = 60_000;
    /**
     * An outro is only learned from a song that played until this close to its end,
     * so a song that was skipped in a quiet part does not get a false outro.
     */
    private static final long OUTRO_LEARN_END_MARGIN_MS = 25_000;
    private static final long OUTRO_MIN_MS = 4_000;
    private static final long OUTRO_MAX_MS = 60_000;
    private static final long TRAILING_SILENCE_MIN_MS = 1_000;

    private static final double MIN_BPM = 70;
    private static final double MAX_BPM = 180;
    private static final long BPM_SKIP_START_MS = 10_000;
    private static final long BPM_MIN_SPAN_MS = 30_000;
    private static final long BPM_MAX_SPAN_MS = 120_000;

    /**
     * If the song started at its beginning in a track of its own, so the analysis times map to
     * song positions. A song that follows another in the same track has the end of the earlier
     * song mixed into its start.
     */
    public final boolean freshTrack;

    // Live values.
    private double loudPowerSum;
    private long loudBlocks;
    private final double[] recent = new double[RECENT_BLOCKS];
    private int recentIndex;
    private int recentCount;
    private double recentPowerSum;

    public volatile long analyzedMs;
    /**
     * Mean loudness of the song's non-silent blocks.
     */
    public volatile double bodyDb = -180.0;
    /**
     * Mean loudness of the last {@link #RECENT_BLOCKS} blocks.
     */
    public volatile double recentDb = -180.0;
    /**
     * How long the audio has been silence, without a break.
     */
    public volatile long silenceMs;
    /**
     * How long the recent loudness has been far below the song loudness, without a break.
     */
    public volatile long quietMs;

    // Recording.
    private float[] blockDb = new float[2048];
    private int blockCount;
    private float[] onsets = new float[16384];
    private int onsetCount;

    // Timeline, written on the main thread.
    public volatile String videoId = "";
    public volatile long durationMs;
    private volatile long timelineOffsetMs = UNSET;
    public volatile boolean timelineBroken;

    public SongAnalysis(boolean freshTrack) {
        this.freshTrack = freshTrack;
    }

    public static double toDb(double power) {
        return power <= 1e-18 ? -180.0 : 10.0 * Math.log10(power);
    }

    /**
     * Playback thread. One block of {@link #BLOCK_MS}, with the mean power of its samples.
     */
    public void addBlock(double power) {
        final double db = toDb(power);

        if (db > SILENCE_DBFS) {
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

        if (blockCount < MAX_BLOCKS) {
            if (blockCount == blockDb.length) blockDb = Arrays.copyOf(blockDb, blockDb.length * 2);
            blockDb[blockCount++] = (float) db;
        }
        analyzedMs += BLOCK_MS;
    }

    /**
     * Playback thread. Onset strength of one hop of {@link #HOP_MS}.
     */
    public void addOnset(double strength) {
        if (onsetCount >= MAX_HOPS) return;
        if (onsetCount == onsets.length) onsets = Arrays.copyOf(onsets, onsets.length * 2);
        onsets[onsetCount++] = (float) strength;
    }

    /**
     * Main thread. Called with the player position while this is the current song,
     * to map the analysis times to song positions and to notice seeks.
     */
    public void onPlayerPosition(long positionMs, long durationMs, String currentVideoId) {
        if (videoId.isEmpty() && analyzedMs >= 3000) videoId = currentVideoId;
        if (!freshTrack || timelineBroken) return;
        this.durationMs = durationMs;

        final long analyzed = analyzedMs;
        if (analyzed < 3000) return;
        final long offset = analyzed - positionMs;

        if (timelineOffsetMs == UNSET) {
            // A song that resumed in the middle is ahead by much more than the buffered audio.
            if (offset < -500 || offset > 3000) {
                timelineBroken = true;
                return;
            }
            timelineOffsetMs = offset;
            videoId = currentVideoId;
        } else if (Math.abs(offset - timelineOffsetMs) > 1500) {
            // Seeked.
            timelineBroken = true;
        }
    }

    /**
     * Any thread, once no more audio of this song is written.
     *
     * @return What was learned, or null if this analysis cannot be trusted.
     */
    @Nullable
    public SongFeatures computeFeatures(long nowSec) {
        if (!freshTrack || timelineBroken || timelineOffsetMs == UNSET
                || videoId.isEmpty() || durationMs <= 0) {
            return null;
        }
        final int blocks = blockCount;
        if (blocks * BLOCK_MS < MIN_LEARN_MS) return null;
        final long offset = timelineOffsetMs;

        // Song loudness.
        double loudSum = 0;
        int loud = 0;
        int firstLoud = -1;
        for (int i = 0; i < blocks; i++) {
            if (blockDb[i] > SILENCE_DBFS) {
                loudSum += Math.pow(10, blockDb[i] / 10.0);
                loud++;
                if (firstLoud < 0) firstLoud = i;
            }
        }
        if (loud == 0) return null;
        final double songDb = toDb(loudSum / loud);
        final long soundStartMs = Math.max(0, firstLoud * BLOCK_MS - offset);

        // Trailing silence, only if it was reached.
        int soundEndBlock = blocks;
        while (soundEndBlock > 0 && blockDb[soundEndBlock - 1] <= SILENCE_DBFS) soundEndBlock--;
        final boolean silenceReached = (blocks - soundEndBlock) * BLOCK_MS >= TRAILING_SILENCE_MIN_MS;
        final long soundEndMs = silenceReached ? Math.max(0, soundEndBlock * BLOCK_MS - offset) : 0;

        // Quiet ending: the part before the sound end that stays far below the song.
        long outroStartMs = 0;
        final long analyzedEndMs = blocks * BLOCK_MS - offset;
        if (analyzedEndMs >= durationMs - OUTRO_LEARN_END_MARGIN_MS) {
            final double threshold = songDb - OUTRO_DROP_DB;
            int outroBlock = soundEndBlock;
            while (outroBlock > 0 && smoothedDb(outroBlock - 1, blocks) <= threshold) outroBlock--;
            final long outroMs = (soundEndBlock - outroBlock) * BLOCK_MS;
            final long startMs = outroBlock * BLOCK_MS - offset;
            if (outroMs >= OUTRO_MIN_MS && outroMs <= OUTRO_MAX_MS && startMs >= durationMs - OUTRO_MAX_MS) {
                outroStartMs = startMs;
            }
        }

        // Tempo, from the part between the intro and the outro.
        double bpm = 0;
        long beatOffsetMs = 0;
        double confidence = 0;
        final int hopsPerBlock = (int) (BLOCK_MS / HOP_MS);
        final int hops = onsetCount;
        int startHop = (int) ((firstLoud * BLOCK_MS + BPM_SKIP_START_MS) / HOP_MS);
        int endHop = outroStartMs > 0
                ? (int) ((outroStartMs + offset) / HOP_MS)
                : Math.min(hops, soundEndBlock * hopsPerBlock) - (int) (5000 / HOP_MS);
        endHop = Math.min(endHop, hops);
        if (endHop - startHop > BPM_MAX_SPAN_MS / HOP_MS) {
            // The middle of the song.
            final int excess = endHop - startHop - (int) (BPM_MAX_SPAN_MS / HOP_MS);
            startHop += excess / 2;
            endHop -= excess - excess / 2;
        }
        if (endHop - startHop >= BPM_MIN_SPAN_MS / HOP_MS) {
            final double[] tempo = estimateTempo(onsets, startHop, endHop);
            if (tempo != null) {
                bpm = tempo[0];
                confidence = tempo[2];
                final double periodMs = 60_000.0 / bpm;
                final double firstBeatMs = (startHop + tempo[1]) * HOP_MS - offset;
                beatOffsetMs = Math.round(((firstBeatMs % periodMs) + periodMs) % periodMs);
            }
        }

        return new SongFeatures(nowSec, durationMs, soundStartMs, soundEndMs, outroStartMs,
                bpm, beatOffsetMs, confidence);
    }

    /**
     * For a song decoded ahead of time from its beginning, where the analysis times are the song positions.
     */
    public void setDecodedTimeline(String videoId, long durationMs) {
        this.videoId = videoId;
        this.durationMs = durationMs;
        this.timelineOffsetMs = 0;
    }

    /**
     * If the playback head of this song's track is its song position: it started at the
     * beginning of the song in a track of its own and was not seeked.
     */
    public boolean hasSongTimeline() {
        return freshTrack && !timelineBroken && timelineOffsetMs != UNSET;
    }

    /**
     * Any thread. The tempo of the audio analyzed so far, for a song that has not been learned yet.
     *
     * @return bpm, beat offset in ms of song position, confidence. Null if unknown.
     */
    @Nullable
    public double[] estimateTempoNow() {
        if (!freshTrack || timelineBroken || timelineOffsetMs == UNSET) return null;
        final float[] strength = onsets;
        // The latest audio is still buffered, it does not matter for a tempo.
        final int endHop = Math.min(onsetCount, strength.length) - (int) (2000 / HOP_MS);
        final int startHop = Math.max((int) (BPM_SKIP_START_MS / HOP_MS),
                endHop - (int) (BPM_MAX_SPAN_MS / HOP_MS));
        if (endHop - startHop < BPM_MIN_SPAN_MS / HOP_MS) return null;

        final double[] tempo = estimateTempo(strength, startHop, endHop);
        if (tempo == null) return null;
        final double periodMs = 60_000.0 / tempo[0];
        final double firstBeatMs = (startHop + tempo[1]) * HOP_MS - timelineOffsetMs;
        return new double[]{tempo[0], ((firstBeatMs % periodMs) + periodMs) % periodMs, tempo[2]};
    }

    /**
     * Loudness over 2 seconds around a block.
     */
    private double smoothedDb(int center, int blocks) {
        final int from = Math.max(0, center - RECENT_BLOCKS / 2);
        final int to = Math.min(blocks, center + RECENT_BLOCKS / 2);
        double sum = 0;
        for (int i = from; i < to; i++) sum += Math.pow(10, blockDb[i] / 10.0);
        return toDb(sum / Math.max(1, to - from));
    }

    /**
     * Tempo by autocorrelation of the onset strength, with a preference for common tempos
     * so a half or double tempo is not chosen.
     *
     * @return bpm, phase of the first beat in hops from startHop, confidence 0 to 1. Null if no tempo stands out.
     */
    @Nullable
    static double[] estimateTempo(float[] onsetStrength, int startHop, int endHop) {
        final int n = endHop - startHop;
        if (n <= 0) return null;

        // Onset strength above its local mean, so steady loudness does not count as beats.
        final double[] o = new double[n];
        final int meanWindow = 25;
        double windowSum = 0;
        for (int i = 0; i < n; i++) {
            windowSum += onsetStrength[startHop + i];
            if (i >= 2 * meanWindow) windowSum -= onsetStrength[startHop + i - 2 * meanWindow];
            final int center = i - meanWindow;
            if (center >= 0) {
                o[center] = Math.max(0, onsetStrength[startHop + center] - windowSum / (2 * meanWindow));
            }
        }

        final int minLag = (int) Math.floor(60_000.0 / MAX_BPM / HOP_MS);
        final int maxLag = (int) Math.ceil(60_000.0 / MIN_BPM / HOP_MS);
        final double[] r = new double[maxLag + 2];
        double rSum = 0;
        for (int lag = minLag - 1; lag <= maxLag + 1; lag++) {
            double sum = 0;
            for (int i = 0; i + lag < n; i++) sum += o[i] * o[i + lag];
            r[lag] = sum / (n - lag);
            if (lag >= minLag && lag <= maxLag) rSum += r[lag];
        }
        final double rMean = rSum / (maxLag - minLag + 1);

        int bestLag = -1;
        double bestScore = 0;
        for (int lag = minLag; lag <= maxLag; lag++) {
            final double bpm = 60_000.0 / (lag * HOP_MS);
            final double octaves = Math.log(bpm / 120.0) / Math.log(2);
            final double weight = Math.exp(-0.5 * (octaves / 0.7) * (octaves / 0.7));
            final double score = r[lag] * weight;
            if (score > bestScore) {
                bestScore = score;
                bestLag = lag;
            }
        }
        if (bestLag < 0 || r[bestLag] <= rMean) return null;

        // Parabolic interpolation between lags.
        final double left = r[bestLag - 1], center = r[bestLag], right = r[bestLag + 1];
        final double denominator = left - 2 * center + right;
        final double shift = denominator == 0 ? 0 : Math.max(-0.5, Math.min(0.5, 0.5 * (left - right) / denominator));
        final double period = bestLag + shift;
        final double bpm = 60_000.0 / (period * HOP_MS);
        final double confidence = Math.max(0, Math.min(1, (center - rMean) / center));

        // Phase: the beat grid that hits the most onset strength.
        int bestPhase = 0;
        double bestPhaseScore = -1;
        for (int phase = 0; phase < (int) Math.ceil(period); phase++) {
            double sum = 0;
            for (double t = phase; t < n; t += period) sum += o[(int) Math.round(t) < n ? (int) Math.round(t) : n - 1];
            if (sum > bestPhaseScore) {
                bestPhaseScore = sum;
                bestPhase = phase;
            }
        }

        return new double[]{bpm, bestPhase, confidence};
    }
}
