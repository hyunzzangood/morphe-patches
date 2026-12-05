/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.automix

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.patch.patch
import app.morphe.patches.music.interaction.crossfade.crossfadePatch
import app.morphe.patches.music.misc.audiosink.audioSinkHookPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.video.information.musicVideoInformationPatch
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import java.util.logging.Logger

private const val EXTENSION_CLASS = "Lapp/morphe/extension/music/patches/AutoMixPatch;"

@Suppress("unused")
val autoMixPatch = patch(
    name = "AutoMix",
    description = "Adds AutoMix, which blends tracks like a DJ: the crossfade starts at the outro of a song, " +
            "the bass of the two songs is swapped and their tempo and beats are matched. " +
            "The next songs of the queue are analyzed ahead of time.",
    default = false
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        // AutoMix chooses when and how long Crossfade blends.
        crossfadePatch,
        // AutoMixPatch.onAudioWritten reads the decoded audio.
        audioSinkHookPatch,
        // What AutoMix learns is stored per video id.
        musicVideoInformationPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        PreferenceScreen.PLAYER.addPreferences(
            SwitchPreference("morphe_music_automix_dj_transitions", summary = true),
            SwitchPreference("morphe_music_automix_effect_transitions", summary = true),
            SwitchPreference("morphe_music_automix_key_shift", summary = true),
            SwitchPreference("morphe_music_automix_smart_crossfade", summary = true),
            SwitchPreference("morphe_music_automix_bass_swap", summary = true),
            SwitchPreference("morphe_music_automix_tempo_match", summary = true),
            SwitchPreference("morphe_music_automix_preanalyze", summary = true),
            SwitchPreference("morphe_music_automix_preanalyze_mobile_data", summary = true),
            SwitchPreference("morphe_music_automix_meter", summary = true),
            SwitchPreference("morphe_music_automix_stem_test", summary = true)
        )

        // Optional: without it the stem separation test reports that the runtime is missing.
        runCatching { installStemRuntime() }.onFailure {
            Logger.getLogger(this::class.java.name).warning("AutoMix: stem runtime not installed: ${it.message}")
        }

        // Optional: without it songs are only learned while they play.
        runCatching {
            QueueWindowFingerprint.let {
                val match = it.instructionMatches.first()
                val listRegister = it.method.getInstruction<FiveRegisterInstruction>(match.index).registerC
                it.method.addInstruction(
                    match.index,
                    "invoke-static/range { v$listRegister .. v$listRegister }, " +
                            "$EXTENSION_CLASS->onQueueWindow(Ljava/util/List;)V"
                )
            }
        }.onFailure {
            Logger.getLogger(this::class.java.name).warning(
                "AutoMix: queue window not found, songs are not analyzed ahead: ${it.message}"
            )
        }
    }
}
