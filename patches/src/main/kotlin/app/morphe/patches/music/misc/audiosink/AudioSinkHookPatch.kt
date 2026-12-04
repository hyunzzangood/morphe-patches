/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.misc.audiosink

import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.util.fiveRegisters

private const val EXTENSION_CLASS = "Lapp/morphe/extension/music/patches/AudioSinkHookPatch;"

/**
 * Routes the decoded audio that ExoPlayer writes to the AudioTrack through the extension,
 * so several patches can read it without each replacing the same call.
 */
internal val audioSinkHookPatch = patch(
    description = "Hooks the audio that the ExoPlayer audio sink writes to the AudioTrack.",
) {
    dependsOn(sharedExtensionPatch)

    execute {
        AudioSinkWriteFingerprint.let {
            val index = it.instructionMatches.first().index

            it.method.replaceInstruction(
                index,
                "invoke-static { ${it.method.fiveRegisters(index)} }, " +
                        "$EXTENSION_CLASS->write(Landroid/media/AudioTrack;Ljava/nio/ByteBuffer;II)I"
            )
        }
    }
}
