/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.audiosink

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

/**
 * DefaultAudioSink.configure(). Only used to find the audio sink class, so the fingerprints
 * below still match after another patch replaced the AudioTrack calls they look for.
 */
internal object AudioSinkConfigureFingerprint : Fingerprint(
    returnType = "V",
    strings = listOf(
        string("Invalid output encoding", StringComparisonType.STARTS_WITH)
    )
)

/**
 * The method of the ExoPlayer audio sink that writes the decoded audio to the AudioTrack.
 * It is the only caller of this AudioTrack.write overload in the app.
 */
internal object AudioSinkWriteFingerprint : Fingerprint(
    classFingerprint = AudioSinkConfigureFingerprint,
    returnType = "V",
    parameters = listOf(),
    filters = listOf(
        methodCall(
            definingClass = "Landroid/media/AudioTrack;",
            name = "write",
            parameters = listOf("Ljava/nio/ByteBuffer;", "I", "I"),
            returnType = "I"
        )
    )
)

/**
 * The method of the same audio sink that applies the player volume to the AudioTrack.
 */
internal object AudioSinkSetVolumeFingerprint : Fingerprint(
    classFingerprint = AudioSinkConfigureFingerprint,
    returnType = "V",
    parameters = listOf(),
    filters = listOf(
        methodCall(
            definingClass = "Landroid/media/AudioTrack;",
            name = "setVolume",
            parameters = listOf("F"),
            returnType = "I"
        )
    )
)
