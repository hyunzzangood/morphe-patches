/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

/**
 * The effects a DJ mixer puts on a song during a transition, on interleaved samples of one track:
 * a tempo synced echo whose repeats get thinner, a noise riser, a vinyl brake, and the cut of the
 * dry song. Timed by the song position of each sample, so a cut lands exactly on its downbeat.
 * One instance per track, only used on its playback thread.
 */
public final class TransitionFx {
    private static final double MAX_DELAY_MS = 2_500;
    private static final double BRAKE_HISTORY_MS = 2_500;
    private static final double FEEDBACK_HIGH_PASS_HZ = 250;
    private static final double FEEDBACK_LOW_PASS_HZ = 5_000;
    private static final double RISER_PEAK = 0.8;
    private static final double RISER_Q = 3;
    private static final double riserK = 1 / RISER_Q;

    private final int sampleRate;
    private final int channels;
    private final double msPerFrame;

    private final double[][] delay;
    private int delayIndex;
    private final double[] feedbackLow;
    private final double[] feedbackHigh;
    private final double highPassCoefficient;
    private final double lowPassCoefficient;

    private final double[][] history;
    private int historyIndex;
    private double brakeReadPosition = -1;

    private final double[] riserIc1;
    private final double[] riserIc2;
    private long noiseState = 0x9E3779B97F4A7C15L;

    public TransitionFx(int sampleRate, int channels) {
        this.sampleRate = Math.max(1, sampleRate);
        this.channels = Math.max(1, channels);
        this.msPerFrame = 1000.0 / this.sampleRate;
        this.delay = new double[this.channels][(int) (MAX_DELAY_MS / msPerFrame) + 1];
        this.history = new double[this.channels][(int) (BRAKE_HISTORY_MS / msPerFrame) + 1];
        this.feedbackLow = new double[this.channels];
        this.feedbackHigh = new double[this.channels];
        this.riserIc1 = new double[this.channels];
        this.riserIc2 = new double[this.channels];
        this.highPassCoefficient = 1 - Math.exp(-2 * Math.PI * FEEDBACK_HIGH_PASS_HZ / this.sampleRate);
        this.lowPassCoefficient = 1 - Math.exp(-2 * Math.PI * FEEDBACK_LOW_PASS_HZ / this.sampleRate);
    }

    private double noise() {
        noiseState ^= noiseState << 13;
        noiseState ^= noiseState >>> 7;
        noiseState ^= noiseState << 17;
        return ((noiseState >>> 11) * (1.0 / (1L << 53))) * 2 - 1;
    }

    /**
     * The outgoing song: echo, riser, brake and cut.
     *
     * @param samples         Interleaved samples, changed in place.
     * @param startPositionMs Song position of the first frame.
     */
    public void processOutgoing(double[] samples, int frames, double startPositionMs, DjPlan plan) {
        final int delayFrames = (int) Math.max(1, Math.min(delay[0].length - 1,
                Math.round(plan.echoDelayMs() / msPerFrame)));
        final double feedback = plan.feedback;
        final int delayLength = delay[0].length;
        final int historyLength = history[0].length;

        double riserG = 0, a1 = 0, a2 = 0, a3 = 0;
        int riserFrame = Integer.MAX_VALUE;

        for (int f = 0; f < frames; f++) {
            final double position = startPositionMs + f * msPerFrame;
            final double dry = plan.outgoingDryAt(position);
            final double send = plan.echoSendAt(position);
            final double brakeRate = plan.brakeRateAt(position);

            // The riser filter sweeps slowly, its coefficients are updated every 32 frames.
            final double riser = plan.riserAt(position);
            if (riser >= 0 && (f - riserFrame >= 32 || riserFrame == Integer.MAX_VALUE)) {
                riserFrame = f;
                final double hz = Math.min(sampleRate * 0.42, 400 * Math.pow(20, riser));
                riserG = Math.tan(Math.PI * hz / sampleRate);
                final double k = 1 / RISER_Q;
                a1 = 1 / (1 + riserG * (riserG + k));
                a2 = riserG * a1;
                a3 = riserG * a2;
            }
            final double riserLevel = riser >= 0 ? RISER_PEAK * riser * riser : 0;
            final double noise = riser >= 0 ? noise() : 0;

            if (brakeRate >= 0 && brakeReadPosition < 0) {
                brakeReadPosition = historyIndex;
            }

            final int readIndex = (delayIndex - delayFrames + delayLength) % delayLength;
            for (int c = 0; c < channels; c++) {
                final int i = f * channels + c;
                final double x = samples[i];
                history[c][historyIndex] = x;

                double y;
                if (brakeRate >= 0) {
                    // Plays the recent audio ever slower, so its pitch falls like a stopping record.
                    y = brakeRate <= 0 ? 0 : readHistory(c, brakeReadPosition, historyLength) * Math.min(1, brakeRate * 1.5);
                } else {
                    y = x * dry;
                }

                if (send > 0 || feedback > 0) {
                    final double echo = delay[c][readIndex];
                    // The repeats lose their lows and highs, like the echo of a DJ mixer.
                    feedbackLow[c] += highPassCoefficient * (echo - feedbackLow[c]);
                    final double highPassed = echo - feedbackLow[c];
                    feedbackHigh[c] += lowPassCoefficient * (highPassed - feedbackHigh[c]);
                    delay[c][delayIndex] = x * send + feedbackHigh[c] * feedback;
                    y += echo;
                }

                if (riserLevel > 0) {
                    // Band pass of a state variable filter, from the topology preserving transform.
                    final double v3 = (c == 0 ? noise : noise()) - riserIc2[c];
                    final double v1 = a1 * riserIc1[c] + a2 * v3;
                    final double v2 = riserIc2[c] + a2 * riserIc1[c] + a3 * v3;
                    riserIc1[c] = 2 * v1 - riserIc1[c];
                    riserIc2[c] = 2 * v2 - riserIc2[c];
                    // Times k for a band pass with unity gain at its center.
                    y += v1 * riserK * riserLevel;
                }
                samples[i] = y;
            }
            delayIndex = (delayIndex + 1) % delayLength;
            historyIndex = (historyIndex + 1) % historyLength;
            if (brakeRate > 0) {
                // Read one frame behind the write position at most.
                brakeReadPosition += brakeRate;
                if (brakeReadPosition >= historyLength) brakeReadPosition -= historyLength;
            }
        }
    }

    private double readHistory(int channel, double position, int length) {
        final int index = (int) Math.floor(position);
        final double fraction = position - index;
        final double a = history[channel][((index % length) + length) % length];
        final double b = history[channel][(((index + 1) % length) + length) % length];
        return a + (b - a) * fraction;
    }

    /**
     * The incoming song: silent until its anchor if it starts under the outgoing song.
     */
    public void processIncoming(double[] samples, int frames, double startPositionMs, DjPlan plan) {
        for (int f = 0; f < frames; f++) {
            final double gain = plan.incomingGateAt(startPositionMs + f * msPerFrame);
            if (gain >= 1) continue;
            for (int c = 0; c < channels; c++) samples[f * channels + c] *= gain;
        }
    }
}
