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

    /**
     * An intro is quieter than the song by more than this.
     */
    private static final double INTRO_DROP_DB = 4.0;
    private static final long INTRO_MAX_MS = 90_000;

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

    private float[] fullOnsets = new float[16384];
    private volatile int key = -1;
    private volatile double keyConfidence;
    @Nullable
    private volatile byte[] vocals;

    // Timeline, written on the main thread.
    public volatile String videoId = "";
    public volatile long durationMs;
    private volatile long timelineOffsetMs = UNSET;
    public volatile boolean timelineBroken;
    /**
     * Decoded ahead of time, so the analysis times are exact song positions.
     */
    private volatile boolean decoded;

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
    public void addOnset(double lowStrength, double fullStrength) {
        if (onsetCount >= MAX_HOPS) return;
        if (onsetCount == onsets.length) {
            onsets = Arrays.copyOf(onsets, onsets.length * 2);
            fullOnsets = Arrays.copyOf(fullOnsets, onsets.length);
        }
        fullOnsets[onsetCount] = (float) fullStrength;
        onsets[onsetCount++] = (float) lowStrength;
    }

    /**
     * Any thread, before {@link #computeFeatures}. The key from the decoded audio.
     */
    public void setKey(int key, double confidence) {
        this.key = key;
        this.keyConfidence = confidence;
    }

    /**
     * Any thread, before {@link #computeFeatures}. The vocal seconds from the decoded audio.
     */
    public void setVocals(@Nullable byte[] vocals) {
        this.vocals = vocals;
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
        long downbeatMs = -1;
        if (endHop - startHop >= BPM_MIN_SPAN_MS / HOP_MS) {
            final double[] tempo = estimateTempo(onsets, startHop, endHop);
            if (tempo != null) {
                bpm = tempo[0];
                confidence = tempo[2];
                final double periodMs = 60_000.0 / bpm;
                final double firstBeatMs = (startHop + tempo[1]) * HOP_MS - offset;
                beatOffsetMs = Math.round(((firstBeatMs % periodMs) + periodMs) % periodMs);

                final int downbeat = estimateDownbeat(startHop + tempo[1], 60_000.0 / bpm / HOP_MS, startHop, endHop);
                if (downbeat >= 0) {
                    // The first downbeat at or after the sound starts, where the song's phrases begin.
                    final double barMs = 4 * periodMs;
                    final double anyDownbeatMs = downbeat * HOP_MS - offset;
                    double first = anyDownbeatMs - Math.floor((anyDownbeatMs - soundStartMs) / barMs) * barMs;
                    // A pickup before the first bar is closer to the sound start than a beat.
                    if (first - soundStartMs > barMs - periodMs / 2) first -= barMs;
                    downbeatMs = Math.max(0, Math.round(first));
                }
            }
        }

        // Quiet intro: the song reaches its own loudness only after it.
        long introEndMs = -1;
        for (int i = Math.max(0, firstLoud); i < blocks && i * BLOCK_MS < INTRO_MAX_MS + offset; i++) {
            if (smoothedDb(i, blocks) >= songDb - INTRO_DROP_DB) {
                introEndMs = Math.max(0, i * BLOCK_MS - offset);
                break;
            }
        }

        return new SongFeatures(nowSec, durationMs, soundStartMs, soundEndMs, outroStartMs,
                bpm, beatOffsetMs, confidence, downbeatMs, introEndMs, key, keyConfidence, decoded,
                songDb, vocals);
    }

    /**
     * Which beat of the bar is the first.
     * <p>
     * Pop, hip-hop and dance music put the snare or clap on beats 2 and 4, the backbeat, which
     * stands out in the full band. Of the other two beats, the first of the bar is where new
     * sections start, so the loudness rises there, and the kick is usually the strongest.
     *
     * @param beatHop Hop of any beat.
     * @return Hop of a downbeat, or -1.
     */
    private int estimateDownbeat(double beatHop, double periodHops, int startHop, int endHop) {
        final double[] full = new double[4];
        final double[] low = new double[4];
        final double[] rise = new double[4];
        final int hopsPerBlock = (int) (BLOCK_MS / HOP_MS);
        final int riseBlocks = 10;

        double first = beatHop - Math.floor((beatHop - startHop) / periodHops) * periodHops;
        int index = 0;
        for (double beat = first; beat < endHop; beat += periodHops, index++) {
            final int hop = (int) Math.round(beat);
            final int slot = index % 4;
            full[slot] += peakAround(fullOnsets, hop, 3);
            low[slot] += peakAround(onsets, hop, 3);
            final int block = hop / hopsPerBlock;
            if (block - riseBlocks >= 0 && block + riseBlocks < blockCount) {
                rise[slot] += Math.max(0, meanDb(block, block + riseBlocks) - meanDb(block - riseBlocks, block));
            }
        }
        if (index < 32) return -1;

        // The backbeat pair has the strongest full band onsets.
        final int candidateA, candidateB;
        if (full[1] + full[3] >= full[0] + full[2]) {
            candidateA = 0;
            candidateB = 2;
        } else {
            candidateA = 1;
            candidateB = 3;
        }
        final double scoreA = 2 * rise[candidateA] / (rise[candidateA] + rise[candidateB] + 1e-9)
                + low[candidateA] / (low[candidateA] + low[candidateB] + 1e-9);
        final double scoreB = 2 * rise[candidateB] / (rise[candidateA] + rise[candidateB] + 1e-9)
                + low[candidateB] / (low[candidateA] + low[candidateB] + 1e-9);
        final int slot = scoreA >= scoreB ? candidateA : candidateB;
        return (int) Math.round(first + slot * periodHops);
    }

    private double peakAround(float[] strength, int hop, int radius) {
        double peak = 0;
        for (int i = Math.max(0, hop - radius); i <= hop + radius && i < onsetCount; i++) {
            peak = Math.max(peak, strength[i]);
        }
        return peak;
    }

    private double meanDb(int fromBlock, int toBlock) {
        double sum = 0;
        for (int i = fromBlock; i < toBlock; i++) sum += Math.pow(10, blockDb[i] / 10.0);
        return toDb(sum / Math.max(1, toBlock - fromBlock));
    }

    /**
     * For a song decoded ahead of time from its beginning, where the analysis times are the song positions.
     */
    public void setDecodedTimeline(String videoId, long durationMs) {
        this.videoId = videoId;
        this.durationMs = durationMs;
        this.timelineOffsetMs = 0;
        this.decoded = true;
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
        double period = bestLag + shift;
        // A lag of several beats pins the period down more finely than one beat: a hop of
        // error there is a fraction of a hop per beat. Over a minute of song that decides
        // whether the beat grid still lands on the beats at the end.
        for (int beats : new int[]{4, 8, 16}) {
            final int multipleLag = (int) Math.round(period * beats);
            if (multipleLag + 4 >= n / 2) break;
            int peakLag = -1;
            double peak = -1;
            final double[] around = new double[9];
            for (int d = -4; d <= 4; d++) {
                final int lag = multipleLag + d;
                double sum = 0;
                for (int i = 0; i + lag < n; i++) sum += o[i] * o[i + lag];
                around[d + 4] = sum / (n - lag);
                if (around[d + 4] > peak) {
                    peak = around[d + 4];
                    peakLag = d + 4;
                }
            }
            if (peakLag <= 0 || peakLag >= 8) continue;
            final double l = around[peakLag - 1], c = around[peakLag], r2 = around[peakLag + 1];
            final double den = l - 2 * c + r2;
            final double fine = den == 0 ? 0 : Math.max(-0.5, Math.min(0.5, 0.5 * (l - r2) / den));
            period = (multipleLag + peakLag - 4 + fine) / beats;
        }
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
