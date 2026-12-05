/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A transition planned the way a DJ mixes two songs, from their analysis.
 * <p>
 * The technique depends on the pair of songs:
 * <ul>
 * <li>Close tempos are beatmatched. Up to 3% apart only the incoming song is stretched,
 * up to 12% both meet in the middle: the outgoing song rides its tempo toward the incoming one
 * over the 16 bars before the mix. Half and double tempos lock two bars against one.</li>
 * <li>A beatmatched blend lasts as long as the incoming song has no vocals yet, 4 to 16 bars,
 * shorter when the energy of the songs differs. Keys that clash are fixed by bending the
 * pitch of the outgoing song a semitone over the last 8 bars, or else mixed percussively:
 * short, and the mids of the two songs never play together.</li>
 * <li>A song that starts singing right away comes in whole ({@link Style#HARD}) under an
 * outgoing song without vocals, or as a drop swap ({@link Style#CUT}) when the outgoing song
 * still sings.</li>
 * <li>Tempos too far apart are not beatmatched: the outgoing song leaves on a phrase with an
 * echo ({@link Style#ECHO_OUT}), a filtered wash into a quieter song ({@link Style#WASH_OUT})
 * or, rarely, a vinyl brake ({@link Style#BRAKE}), and the next song starts on its own beat.
 * A riser builds up to a much more energetic song.</li>
 * </ul>
 * The effects of the outgoing song are timed by its song position, in {@link TransitionFx}.
 */
public final class DjPlan {

    public enum Style {
        /**
         * Beatmatched, the incoming song has an intro without vocals to blend over.
         */
        BLEND,
        /**
         * Beatmatched with clashing keys: short, the mids are never played by both songs.
         */
        PERCUSSIVE,
        /**
         * Beatmatched, the incoming song starts loud and comes in whole.
         */
        HARD,
        /**
         * The outgoing song stops on a downbeat with a short echo, the next one starts on it.
         */
        CUT,
        ECHO_OUT,
        WASH_OUT,
        BRAKE,
        /**
         * The outgoing song sings until its end, so it ends by itself and the next song follows.
         */
        PLAY_OUT;

        public boolean isEffect() {
            return ordinal() >= CUT.ordinal();
        }

        String label() {
            return switch (this) {
                case BLEND -> "blend";
                case PERCUSSIVE -> "percussive blend";
                case HARD -> "hard start";
                case CUT -> "drop swap";
                case ECHO_OUT -> "echo out";
                case WASH_OUT -> "wash out";
                case BRAKE -> "brake";
                case PLAY_OUT -> "play out";
            };
        }
    }

    private static final double CUT_DB = -24.0;
    /**
     * Longer blends than this drag, even when the intro is long.
     */
    private static final long MAX_BLEND_MS = 40_000;
    public static final double MAX_INCOMING_ONLY_STRETCH = 0.03;
    public static final double MAX_SPLIT_STRETCH = 0.12;
    private static final double ENERGY_SHORTER_DB = 6;
    private static final double ENERGY_SHORTEST_DB = 9;
    private static final double ENERGY_UP_DB = 4;
    private static final double ENERGY_DOWN_DB = -3;
    /**
     * A brake is a strong effect, only for a big drop in energy.
     */
    private static final double ENERGY_DROP_DB = -8;
    private static final int RIDE_BARS = 16;
    private static final int BEND_BARS = 8;
    private static final double GATE_MS = 15;
    private static final double DRY_CUT_MS = 5;
    /**
     * The next song starts this much before the sound of a song that plays out ends.
     */
    private static final long PLAY_OUT_OVERLAP_MS = 250;

    public final String outgoingVideoId;
    public final String incomingVideoId;
    public final SongFeatures outgoing;
    public final SongFeatures incoming;
    public final Style style;
    /**
     * Why this technique was chosen, for the log.
     */
    public final String why;
    /**
     * Outgoing beats per incoming beat when beatmatched, 1 otherwise.
     */
    public final double multiple;
    public final double incomingSpeed;
    /**
     * Speed the outgoing song rides to by the mix point.
     */
    public final double outgoingSpeed;
    /**
     * Semitones the outgoing song bends to by the mix point.
     */
    public final int semitones;
    /**
     * One bar of the outgoing song in song time.
     */
    public final double barMs;
    /**
     * Bars of a beatmatched blend, 0 for the effect styles.
     */
    public final int bars;
    /**
     * Outgoing song position at which {@link #incomingAnchorMs} of the incoming song plays.
     */
    public final long mixPointMs;
    /**
     * Song position of the incoming song that lands on the mix point: its first downbeat,
     * or where its sound starts if it has no beat grid.
     */
    public final long incomingAnchorMs;
    /**
     * Wall time from the start of the incoming song to its anchor.
     */
    public final long prerollMs;
    /**
     * Wall time from the anchor to the end of the transition.
     */
    public final long spanMs;
    /**
     * Outgoing song position at which the crossfade is triggered, so the next song has time to load.
     */
    public final long triggerAtMs;
    public final long rideStartMs;
    public final long bendStartMs;
    /**
     * Outgoing song position where the dry outgoing song stops in the effect styles.
     */
    public final long cutAtMs;
    private final double sendLeadMs;
    private final double fxLeadMs;
    private final double tailMs;
    public final double echoBeats;
    public final double feedback;
    public final boolean riser;
    /**
     * If the incoming song is silent until its anchor, because it starts under the outgoing song.
     */
    private final boolean gateIncoming;
    public final boolean keysCompatible;
    public final double energyDelta;

    private static final class Draft {
        Style style;
        String why = "";
        double multiple = 1, incomingSpeed = 1, outgoingSpeed = 1;
        int semitones;
        double barMs;
        int bars;
        long mixPointMs, incomingAnchorMs, prerollMs, spanMs, triggerAtMs, rideStartMs, bendStartMs, cutAtMs;
        double sendLeadMs, fxLeadMs, tailMs, echoBeats, feedback;
        boolean riser, gateIncoming, keysCompatible;
        double energyDelta;
    }

    private DjPlan(String outgoingVideoId, String incomingVideoId, SongFeatures outgoing, SongFeatures incoming, Draft d) {
        this.outgoingVideoId = outgoingVideoId;
        this.incomingVideoId = incomingVideoId;
        this.outgoing = outgoing;
        this.incoming = incoming;
        this.style = d.style;
        this.why = d.why;
        this.multiple = d.multiple;
        this.incomingSpeed = d.incomingSpeed;
        this.outgoingSpeed = d.outgoingSpeed;
        this.semitones = d.semitones;
        this.barMs = d.barMs;
        this.bars = d.bars;
        this.mixPointMs = d.mixPointMs;
        this.incomingAnchorMs = d.incomingAnchorMs;
        this.prerollMs = d.prerollMs;
        this.spanMs = d.spanMs;
        this.triggerAtMs = d.triggerAtMs;
        this.rideStartMs = d.rideStartMs;
        this.bendStartMs = d.bendStartMs;
        this.cutAtMs = d.cutAtMs;
        this.sendLeadMs = d.sendLeadMs;
        this.fxLeadMs = d.fxLeadMs;
        this.tailMs = d.tailMs;
        this.echoBeats = d.echoBeats;
        this.feedback = d.feedback;
        this.riser = d.riser;
        this.gateIncoming = d.gateIncoming;
        this.keysCompatible = d.keysCompatible;
        this.energyDelta = d.energyDelta;
    }

    private static boolean usable(@Nullable SongFeatures features) {
        return features != null && features.decoded && features.bpm > 0 && features.downbeatMs >= 0
                && features.bpmConfidence >= TempoMatcher.MIN_CONFIDENCE;
    }

    /**
     * The speed that plays the incoming beats at the outgoing tempo, counting a half or double
     * tempo as the same, however far apart.
     *
     * @param multiple Receives how many outgoing beats one incoming beat spans.
     */
    static double closestSpeed(double outBpm, double inBpm, double[] multiple) {
        double best = 0;
        for (double m : new double[]{1, 2, 0.5}) {
            final double speed = outBpm / (inBpm * m);
            if (best == 0 || Math.abs(Math.log(speed)) < Math.abs(Math.log(best))) {
                best = speed;
                multiple[0] = m;
            }
        }
        return best;
    }

    /**
     * @param positionMs  Current position of the outgoing song.
     * @param durationMs  Duration of the outgoing song as the player reports it.
     * @param loadLeadMs  Time the next song needs to load before it can start.
     * @param effects     If the effect styles may be used.
     * @param keyShift    If the pitch of the outgoing song may bend to fix a key clash.
     * @param reasonOut   Receives why no plan was made.
     */
    @Nullable
    public static DjPlan plan(String outgoingVideoId, @Nullable SongFeatures outgoing,
                              String incomingVideoId, @Nullable SongFeatures incoming,
                              long positionMs, long durationMs, long loadLeadMs,
                              boolean effects, boolean keyShift, String[] reasonOut) {
        if (!usable(outgoing)) {
            reasonOut[0] = "this song has no beat grid yet";
            return null;
        }
        if (incoming == null || !incoming.decoded) {
            reasonOut[0] = "next song not analyzed yet";
            return null;
        }
        final double outEnergy = outgoing.energy(), inEnergy = incoming.energy();
        final double energyDelta = Double.isNaN(outEnergy) || Double.isNaN(inEnergy) ? 0 : inEnergy - outEnergy;

        String notMatched;
        if (usable(incoming)) {
            final double[] multiple = {1};
            final double speed = closestSpeed(outgoing.bpm, incoming.bpm, multiple);
            final double stretch = Math.abs(speed - 1);
            if (stretch <= MAX_SPLIT_STRETCH) {
                final double incomingSpeed, outgoingSpeed;
                if (stretch <= MAX_INCOMING_ONLY_STRETCH) {
                    incomingSpeed = speed;
                    outgoingSpeed = 1;
                } else {
                    // Both move half way, in ratio.
                    incomingSpeed = Math.sqrt(speed);
                    outgoingSpeed = 1 / Math.sqrt(speed);
                }
                final DjPlan plan = planMatched(outgoingVideoId, outgoing, incomingVideoId, incoming,
                        positionMs, durationMs, loadLeadMs, effects, keyShift,
                        multiple[0], incomingSpeed, outgoingSpeed, energyDelta, reasonOut);
                if (plan != null) return plan;
                notMatched = reasonOut[0];
            } else {
                notMatched = String.format(Locale.US, "tempos too far apart (%.0f and %.0f BPM)",
                        outgoing.bpm, incoming.bpm);
            }
        } else {
            notMatched = "next song has no beat grid";
        }
        if (!effects) {
            reasonOut[0] = notMatched;
            return null;
        }
        return planEffect(outgoingVideoId, outgoing, incomingVideoId, incoming, positionMs, durationMs,
                loadLeadMs, null, notMatched, energyDelta, reasonOut);
    }

    @Nullable
    private static DjPlan planMatched(String outgoingVideoId, SongFeatures outgoing,
                                      String incomingVideoId, SongFeatures incoming,
                                      long positionMs, long durationMs, long loadLeadMs,
                                      boolean effects, boolean keyShift,
                                      double multiple, double incomingSpeed, double outgoingSpeed,
                                      double energyDelta, String[] reasonOut) {
        final double barMs = 4 * 60_000.0 / outgoing.bpm;
        final double wallBarMs = barMs / outgoingSpeed;
        final long prerollMs = Math.round(incoming.downbeatMs / incomingSpeed);

        // The blend can last until the incoming song sings, or else until its quiet intro ends.
        long blendableUntil;
        if (incoming.knowsVocals()) {
            final long firstVocal = incoming.firstVocalFrom(incoming.downbeatMs);
            blendableUntil = firstVocal >= 0 ? firstVocal
                    : incoming.soundEndMs > 0 ? incoming.soundEndMs : incoming.durationMs;
        } else {
            blendableUntil = Math.max(incoming.introEndMs, incoming.downbeatMs);
        }
        final double introBars = Math.max(0, (blendableUntil - incoming.downbeatMs) / incomingSpeed / wallBarMs);

        final boolean compatible = SongFeatures.keysCompatible(outgoing.key, incoming.key);
        int semitones = 0;
        if (!compatible && keyShift && outgoing.key >= 0 && incoming.key >= 0) {
            for (int shift : new int[]{1, -1}) {
                if (SongFeatures.keysCompatible(SongFeatures.transpose(outgoing.key, shift), incoming.key)) {
                    semitones = shift;
                    break;
                }
            }
        }

        final boolean hardStart = introBars < 4;
        Style style;
        int bars;
        final StringBuilder why = new StringBuilder();
        if (hardStart) {
            style = Style.HARD;
            bars = 4;
            why.append(incoming.knowsVocals() ? "next song sings within 4 bars" : "next song starts loud");
        } else {
            bars = introBars >= 16 ? 16 : introBars >= 8 ? 8 : 4;
            style = compatible || semitones != 0 ? Style.BLEND : Style.PERCUSSIVE;
            why.append(String.format(Locale.US, "%.0f bars before the next song sings", introBars));
            if (style == Style.PERCUSSIVE) {
                bars = 4;
                why.append(", keys clash");
            }
            final double energy = Math.abs(energyDelta);
            if (energy >= ENERGY_SHORTEST_DB) {
                bars = 4;
            } else if (energy >= ENERGY_SHORTER_DB) {
                bars = Math.min(bars, 8);
            }
            if (energy >= ENERGY_SHORTER_DB) why.append(String.format(Locale.US, ", energy %+.1f", energyDelta));
            while (bars > 4 && bars * wallBarMs > MAX_BLEND_MS) bars /= 2;
        }
        if (semitones != 0) why.append(String.format(Locale.US, ", bends %+d semitone", semitones));
        if (outgoingSpeed != 1) why.append(", tempo ride");
        if (multiple != 1) why.append(multiple > 1 ? ", half time" : ", double time");

        final long soundEnd = outgoing.soundEndMs > 0 ? outgoing.soundEndMs : durationMs;
        final double phraseMs = (bars >= 8 ? 8 : 4) * barMs;
        final double blendMs = bars * barMs;
        final boolean rides = outgoingSpeed != 1 || semitones != 0;
        final long earliestMix = positionMs + Math.round((loadLeadMs + prerollMs) * Math.max(1, outgoingSpeed))
                + (rides ? Math.round(8 * barMs) : 0);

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

        // A song that starts singing must not land on the vocals of the outgoing one.
        if (hardStart && effects) {
            final boolean outgoingSings = outgoing.knowsVocals()
                    ? outgoing.vocalIn(chosen, Math.round(chosen + 0.5 * blendMs))
                    : !(outgoing.outroStartMs > 0 && chosen >= outgoing.outroStartMs - barMs);
            if (outgoingSings) {
                final DjPlan cut = planEffect(outgoingVideoId, outgoing, incomingVideoId, incoming,
                        positionMs, durationMs, loadLeadMs, Style.CUT,
                        why + (outgoing.knowsVocals() ? " while this one sings" : ", this one may sing"),
                        energyDelta, reasonOut);
                if (cut != null) return cut;
            }
        }

        final Draft d = new Draft();
        d.style = style;
        d.why = why.toString();
        d.multiple = multiple;
        d.incomingSpeed = incomingSpeed;
        d.outgoingSpeed = outgoingSpeed;
        d.semitones = semitones;
        d.barMs = barMs;
        d.bars = bars;
        d.mixPointMs = chosen;
        d.incomingAnchorMs = incoming.downbeatMs;
        d.prerollMs = prerollMs;
        d.spanMs = Math.round(bars * wallBarMs);
        d.rideStartMs = outgoingSpeed != 1 ? Math.max(positionMs + 1000, Math.round(chosen - RIDE_BARS * barMs)) : chosen;
        d.bendStartMs = semitones != 0 ? Math.max(positionMs + 1000, Math.round(chosen - BEND_BARS * barMs)) : chosen;
        d.cutAtMs = -1;
        d.keysCompatible = compatible;
        d.energyDelta = energyDelta;
        final DjPlan plan = new DjPlan(outgoingVideoId, incomingVideoId, outgoing, incoming, d);
        d.triggerAtMs = plan.positionBefore(chosen, prerollMs + loadLeadMs);
        return new DjPlan(outgoingVideoId, incomingVideoId, outgoing, incoming, d);
    }

    @Nullable
    private static DjPlan planEffect(String outgoingVideoId, SongFeatures outgoing,
                                     String incomingVideoId, SongFeatures incoming,
                                     long positionMs, long durationMs, long loadLeadMs,
                                     @Nullable Style forced, String why, double energyDelta, String[] reasonOut) {
        final double barMs = 4 * 60_000.0 / outgoing.bpm;
        final double beatMs = barMs / 4;
        // A song that opens with a voice, a spoken intro, starts from its first sound: its first
        // beat can come after the first words, or be no beat at all.
        final long firstVoice = incoming.firstVocalFrom(0);
        final boolean opensWithVoice = firstVoice >= 0
                && firstVoice < Math.max(incoming.downbeatMs, incoming.soundStartMs) + 2000;
        final long anchor = usable(incoming) && !opensWithVoice
                ? incoming.downbeatMs : Math.max(0, incoming.soundStartMs);
        final long preroll = anchor;

        final Style style;
        if (forced != null) {
            style = forced;
        } else if (energyDelta <= ENERGY_DROP_DB && outgoing.outroStartMs <= 0
                && incoming.introEndMs - incoming.soundStartMs >= 4000) {
            style = Style.BRAKE;
        } else if (energyDelta <= ENERGY_DOWN_DB) {
            style = Style.WASH_OUT;
        } else {
            style = Style.ECHO_OUT;
        }
        final boolean riser = (style == Style.ECHO_OUT || style == Style.CUT) && energyDelta >= ENERGY_UP_DB;

        final Draft d = new Draft();
        d.style = style;
        d.riser = riser;
        double gapMs;
        switch (style) {
            case CUT -> {
                d.echoBeats = 0.5;
                d.feedback = 0.3;
                d.tailMs = barMs;
                d.sendLeadMs = beatMs / 2;
                gapMs = 0;
            }
            case WASH_OUT -> {
                d.echoBeats = 0.75;
                d.feedback = 0.65;
                d.tailMs = Math.min(4 * barMs, 9000);
                d.sendLeadMs = barMs;
                gapMs = 2 * barMs;
            }
            case BRAKE -> {
                d.echoBeats = 0;
                d.feedback = 0;
                d.tailMs = 2 * beatMs;
                d.sendLeadMs = 0;
                gapMs = 3 * beatMs;
            }
            default -> {
                d.echoBeats = riser ? 0.5 : 1;
                d.feedback = 0.5;
                d.tailMs = 2 * barMs;
                d.sendLeadMs = beatMs;
                gapMs = riser ? 0 : barMs;
            }
        }
        d.fxLeadMs = riser || style == Style.WASH_OUT ? 2 * barMs : d.sendLeadMs;

        final long soundEnd = outgoing.soundEndMs > 0 ? outgoing.soundEndMs : durationMs;
        final long playsUntil = Math.min(durationMs, outgoing.durationMs > 0 ? outgoing.durationMs : durationMs) - 300;

        // Every downbeat where the cut and its tail still fit, latest first.
        final List<Long> candidates = new ArrayList<>();
        for (long k = (long) Math.floor((soundEnd - beatMs - outgoing.downbeatMs) / barMs); k >= 0; k--) {
            final long cut = Math.round(outgoing.downbeatMs + k * barMs);
            final long start = startOf(cut, gapMs, preroll);
            if (Math.min(start, Math.round(cut - d.fxLeadMs)) - loadLeadMs < positionMs + 500) break;
            if (cut + d.tailMs > playsUntil) continue;
            candidates.add(cut);
        }

        Long chosen;
        String placement = "";
        final long lastVoice = outgoing.lastVocalEnd();
        if (lastVoice > 0) {
            // After the last sung line, on the first phrase, 4 bars or bar that follows it.
            chosen = firstOnGrid(candidates, lastVoice, outgoing.downbeatMs, barMs);
            if (chosen == null) {
                // It sings until its end: cutting would drop its last line.
                return planPlayOut(outgoingVideoId, outgoing, incomingVideoId, incoming, positionMs, loadLeadMs,
                        why, energyDelta, anchor, soundEnd, playsUntil, beatMs, barMs, reasonOut);
            }
            placement = ", after its last line";
        } else {
            // A quiet outro is where a DJ mixes out, otherwise the last phrase.
            chosen = lastOnGrid(candidates, outgoing.outroStartMs > 0 ? Math.round(outgoing.outroStartMs + barMs) : Long.MAX_VALUE,
                    outgoing.downbeatMs, barMs);
            if (chosen == null) chosen = lastOnGrid(candidates, Long.MAX_VALUE, outgoing.downbeatMs, barMs);
        }
        if (chosen == null) {
            reasonOut[0] = why + ", and no phrase left to mix out on";
            return null;
        }
        final long cut = chosen;
        final long start = startOf(cut, gapMs, preroll);
        final long anchorAt = start + preroll;

        d.why = why + (Math.abs(energyDelta) >= 0.05 ? String.format(Locale.US, ", energy %+.1f", energyDelta) : "")
                + (riser ? ", riser" : "") + placement + (opensWithVoice ? ", next song opens with a voice" : "");
        d.barMs = barMs;
        d.mixPointMs = anchorAt;
        d.incomingAnchorMs = anchor;
        d.prerollMs = preroll;
        d.spanMs = Math.max(Math.round(beatMs), Math.round(cut + d.tailMs - anchorAt));
        d.cutAtMs = cut;
        d.rideStartMs = anchorAt;
        d.bendStartMs = anchorAt;
        d.gateIncoming = gapMs == 0;
        d.keysCompatible = SongFeatures.keysCompatible(outgoing.key, incoming.key);
        d.energyDelta = energyDelta;
        d.triggerAtMs = Math.min(start, Math.round(cut - d.fxLeadMs)) - loadLeadMs;
        return new DjPlan(outgoingVideoId, incomingVideoId, outgoing, incoming, d);
    }

    private static boolean onGrid(long cut, long downbeatMs, double barMs, int gridBars) {
        return Math.round((cut - downbeatMs) / barMs) % gridBars == 0;
    }

    /**
     * The earliest candidate at or after a position, on the grid of phrases, else of 4 bars, else any bar.
     */
    @Nullable
    private static Long firstOnGrid(List<Long> candidates, long fromMs, long downbeatMs, double barMs) {
        for (int grid : new int[]{8, 4, 1}) {
            Long best = null;
            for (long cut : candidates) {
                if (cut >= fromMs && onGrid(cut, downbeatMs, barMs, grid) && (best == null || cut < best)) best = cut;
            }
            if (best != null) return best;
        }
        return null;
    }

    /**
     * The latest candidate at or before a position, on the grid of phrases, else of 4 bars, else any bar.
     */
    @Nullable
    private static Long lastOnGrid(List<Long> candidates, long untilMs, long downbeatMs, double barMs) {
        for (int grid : new int[]{8, 4, 1}) {
            for (long cut : candidates) {
                if (cut <= untilMs && onGrid(cut, downbeatMs, barMs, grid)) return cut;
            }
        }
        return null;
    }

    /**
     * The outgoing song ends by itself, and the next song starts as its sound ends.
     */
    @Nullable
    private static DjPlan planPlayOut(String outgoingVideoId, SongFeatures outgoing,
                                      String incomingVideoId, SongFeatures incoming,
                                      long positionMs, long loadLeadMs, String why, double energyDelta,
                                      long anchor, long soundEnd, long playsUntil, double beatMs, double barMs,
                                      String[] reasonOut) {
        final long end = Math.min(soundEnd, playsUntil);
        final long start = end - PLAY_OUT_OVERLAP_MS;
        if (start - loadLeadMs < positionMs + 500) {
            reasonOut[0] = why + ", and too late to play the song out";
            return null;
        }
        final Draft d = new Draft();
        d.style = Style.PLAY_OUT;
        d.why = why + ", this song sings until its end";
        d.barMs = barMs;
        d.mixPointMs = start + anchor;
        d.incomingAnchorMs = anchor;
        d.prerollMs = anchor;
        d.spanMs = Math.max(Math.round(beatMs), end - d.mixPointMs);
        d.cutAtMs = end;
        d.rideStartMs = d.mixPointMs;
        d.bendStartMs = d.mixPointMs;
        d.keysCompatible = SongFeatures.keysCompatible(outgoing.key, incoming.key);
        d.energyDelta = energyDelta;
        d.triggerAtMs = start - loadLeadMs;
        return new DjPlan(outgoingVideoId, incomingVideoId, outgoing, incoming, d);
    }

    /**
     * Outgoing song position at which the incoming song starts playing.
     */
    private static long startOf(long cut, double gapMs, long preroll) {
        if (gapMs == 0) return cut - preroll;
        return Math.round(cut + Math.max(0, gapMs - preroll));
    }

    // Tempo ride and pitch bend of the outgoing song.

    public boolean rides() {
        return outgoingSpeed != 1 || semitones != 0;
    }

    public double outgoingSpeedAt(double positionMs) {
        if (outgoingSpeed == 1 || positionMs <= rideStartMs) return 1;
        if (positionMs >= mixPointMs) return outgoingSpeed;
        return 1 + (outgoingSpeed - 1) * (positionMs - rideStartMs) / (mixPointMs - rideStartMs);
    }

    public double outgoingPitchAt(double positionMs) {
        if (semitones == 0 || positionMs <= bendStartMs) return 1;
        final double u = positionMs >= mixPointMs ? 1 : (positionMs - bendStartMs) / (mixPointMs - bendStartMs);
        return Math.pow(2, semitones * u / 12.0);
    }

    /**
     * Wall time the outgoing song takes from one song position to a later one, with its ride.
     */
    public double outgoingWallMs(double fromMs, double toMs) {
        if (toMs <= fromMs) return toMs - fromMs;
        if (outgoingSpeed == 1) return toMs - fromMs;
        final int steps = 64;
        final double step = (toMs - fromMs) / steps;
        double wall = 0;
        for (int i = 0; i < steps; i++) wall += step / outgoingSpeedAt(fromMs + (i + 0.5) * step);
        return wall;
    }

    /**
     * The outgoing song position that is a wall time before another one.
     */
    private long positionBefore(long positionMs, double wallMs) {
        double low = positionMs - wallMs * 1.5 - 1, high = positionMs;
        for (int i = 0; i < 40; i++) {
            final double middle = (low + high) / 2;
            if (outgoingWallMs(middle, positionMs) > wallMs) low = middle;
            else high = middle;
        }
        return Math.round(high);
    }

    /**
     * Wall time of the whole crossfade, from the start of the incoming song.
     */
    public long totalMs() {
        return prerollMs + spanMs;
    }

    /**
     * How long to hold the loaded incoming song, so its anchor lands on the mix point.
     * A mix point that has already passed falls back to the next bar.
     *
     * @param outgoingPositionMs Song position of the outgoing song now.
     * @param incomingPositionMs Song position the incoming song will start from.
     */
    public long startDelayMs(long outgoingPositionMs, long incomingPositionMs) {
        final double untilAnchor = (incomingAnchorMs - incomingPositionMs) / incomingSpeed;
        double delay = outgoingWallMs(outgoingPositionMs, mixPointMs) - untilAnchor;
        final double wallBarMs = barMs / outgoingSpeed;
        if (delay < 0) delay = ((delay % wallBarMs) + wallBarMs) % wallBarMs;
        return Math.round(delay);
    }

    /**
     * Progress through the transition: 0 at the mix point, 1 at its end. Negative during the preroll.
     */
    public double progress(long elapsedSinceStartMs) {
        return (elapsedSinceStartMs - prerollMs) / (double) Math.max(1, spanMs);
    }

    private double oneBeat() {
        return 1.0 / (4 * Math.max(1, bars));
    }

    /**
     * Gain in dB from from to to while progress goes from start to end, linear in dB.
     */
    private static double ramp(double progress, double start, double end, double from, double to) {
        if (progress <= start) return from;
        if (progress >= end) return to;
        return from + (to - from) * (progress - start) / (end - start);
    }

    private static final double[] FLAT = {0, 0, 0};

    /**
     * EQ of a beatmatched blend, by its progress. Flat for the effect styles, whose outgoing
     * EQ follows the song position in {@link #outgoingEqAt}.
     *
     * @return Low, mid and high gain in dB.
     */
    public double[] eqGainsDb(boolean isOutgoing, double progress) {
        if (style.isEffect()) return FLAT;
        final double beat = oneBeat();
        if (style == Style.HARD) {
            if (!isOutgoing) return new double[]{0, 0, 0};
            return new double[]{
                    ramp(progress, 0, beat, 0, CUT_DB),
                    ramp(progress, 0, 0.5, 0, CUT_DB),
                    ramp(progress, 0.25, 1, 0, CUT_DB)
            };
        }
        if (style == Style.PERCUSSIVE) {
            // The outgoing mids leave before the incoming ones come in.
            if (isOutgoing) {
                return new double[]{
                        ramp(progress, 0.5, 0.5 + beat, 0, CUT_DB),
                        ramp(progress, 0, 0.25, 0, CUT_DB),
                        ramp(progress, 0.75, 1, 0, CUT_DB)
                };
            }
            return new double[]{
                    ramp(progress, 0.5, 0.5 + beat, CUT_DB, 0),
                    ramp(progress, 0.5 - beat, 0.5, CUT_DB, 0),
                    ramp(progress, 0, 0.25, CUT_DB, 0)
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
        // The effect styles play the incoming song whole, a gate keeps its start silent if needed.
        if (style.isEffect()) return 1;
        if (progress <= 0) return 0;
        final double rampEnd = style == Style.HARD ? oneBeat() : 0.125;
        final double t = Math.min(1, progress / rampEnd);
        return (float) (t * t * (3 - 2 * t));
    }

    public float outgoingVolume(double progress) {
        // The effects end the outgoing song themselves.
        if (style.isEffect()) return progress >= 1 ? 0 : 1;
        final double fadeStart = style == Style.HARD ? 0 : 0.75;
        if (progress <= fadeStart) return 1;
        if (progress >= 1) return 0;
        return (float) Math.cos((progress - fadeStart) / (1 - fadeStart) * Math.PI / 2);
    }

    // Effects of the outgoing song, by the song position of its audio.

    /**
     * Gain of the dry outgoing song.
     */
    public double outgoingDryAt(double positionMs) {
        if (!style.isEffect() || positionMs < cutAtMs) return 1;
        return Math.max(0, 1 - (positionMs - cutAtMs) / DRY_CUT_MS);
    }

    /**
     * How much of the outgoing song goes into the echo.
     */
    public double echoSendAt(double positionMs) {
        if (echoBeats <= 0 || sendLeadMs <= 0) return 0;
        final double start = cutAtMs - sendLeadMs;
        if (positionMs < start || positionMs >= cutAtMs + DRY_CUT_MS) return 0;
        return Math.min(1, (positionMs - start) / sendLeadMs);
    }

    public double echoDelayMs() {
        return echoBeats * barMs / 4;
    }

    /**
     * Progress of the riser, 0 to 1, or -1 when it does not play.
     */
    public double riserAt(double positionMs) {
        if (!riser) return -1;
        final double start = cutAtMs - 2 * barMs;
        if (positionMs < start || positionMs >= cutAtMs) return -1;
        return (positionMs - start) / (2 * barMs);
    }

    /**
     * Playback rate of the vinyl brake, 1 to 0, or -1 before it starts.
     */
    public double brakeRateAt(double positionMs) {
        if (style != Style.BRAKE || positionMs < cutAtMs) return -1;
        return Math.max(0, 1 - (positionMs - cutAtMs) / tailMs);
    }

    /**
     * EQ of the outgoing song in the effect styles: the wash filters out its lows and mids.
     */
    public double[] outgoingEqAt(double positionMs) {
        if (style != Style.WASH_OUT) return FLAT;
        final double u = Math.max(0, Math.min(1, (positionMs - (cutAtMs - 2 * barMs)) / (2 * barMs)));
        return new double[]{CUT_DB * u, -9 * u, 0};
    }

    /**
     * Gain of the incoming song by its song position.
     */
    public double incomingGateAt(double positionMs) {
        if (!gateIncoming) return 1;
        final double start = incomingAnchorMs - GATE_MS;
        if (positionMs <= start) return 0;
        return Math.min(1, (positionMs - start) / GATE_MS);
    }

    public boolean gatesIncoming() {
        return gateIncoming;
    }

    @Override
    public String toString() {
        final String keys = String.format(Locale.US, "keys %s -> %s%s",
                SongFeatures.keyName(outgoing.key), SongFeatures.keyName(incoming.key),
                keysCompatible ? "" : " clash");
        if (style.isEffect()) {
            return String.format(Locale.US, "%s at %.1fs, next song at %.1fs (%s, %s, %.1f -> %.1f BPM)",
                    style.label(), cutAtMs / 1000.0, mixPointMs / 1000.0, why, keys, outgoing.bpm, incoming.bpm);
        }
        return String.format(Locale.US, "%d bars %s at %.1fs (%s, %s, %.1f -> %.1f BPM, speeds %.3f/%.3f)",
                bars, style.label(), mixPointMs / 1000.0, why, keys, outgoing.bpm, incoming.bpm,
                outgoingSpeed, incomingSpeed);
    }
}
