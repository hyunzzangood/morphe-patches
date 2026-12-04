/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches;

import android.media.AudioTrack;

import java.nio.ByteBuffer;

/**
 * Hands the audio that the ExoPlayer audio sink writes to the AudioTrack to the patches that read it.
 * Each reader gets its own view of only the written bytes, so none of them can change the
 * position of the sink's buffer.
 */
@SuppressWarnings("unused")
public final class AudioSinkHookPatch {

    private AudioSinkHookPatch() {
    }

    /**
     * Injection point. Replaces {@code AudioTrack.write(ByteBuffer, int, int)} of the audio sink.
     */
    public static int write(AudioTrack track, ByteBuffer buffer, int sizeInBytes, int writeMode) {
        final int position = buffer.position();
        // The bass swap of an AutoMix crossfade writes a filtered copy, readers still get the original.
        final int written = AutoMixPatch.shouldProcess(track)
                ? AutoMixPatch.writeWithBassSwap(track, buffer, sizeInBytes, writeMode)
                : track.write(buffer, sizeInBytes, writeMode);
        if (written <= 0) return written;

        AutoMixPatch.onAudioWritten(track, writtenView(buffer, position, written));

        return written;
    }

    private static ByteBuffer writtenView(ByteBuffer buffer, int position, int length) {
        ByteBuffer view = buffer.duplicate();
        view.order(buffer.order());
        view.limit(position + length);
        view.position(position);
        return view;
    }
}
