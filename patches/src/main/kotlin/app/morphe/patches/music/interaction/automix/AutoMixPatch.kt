/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.automix

import app.morphe.patcher.patch.patch
import app.morphe.patches.music.misc.audiosink.audioSinkHookPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference

@Suppress("unused")
val autoMixPatch = patch(
    name = "AutoMix",
    description = "Adds AutoMix, which analyzes the playing audio to blend tracks like a DJ. " +
            "This early version only measures the audio loudness and logs it.",
    default = false
) {
    dependsOn(
        sharedExtensionPatch,
        settingsPatch,
        // AutoMixPatch.onAudioWritten reads the decoded audio.
        audioSinkHookPatch
    )

    compatibleWith(COMPATIBILITY_YOUTUBE_MUSIC)

    execute {
        PreferenceScreen.PLAYER.addPreferences(
            SwitchPreference("morphe_music_automix_meter", summary = true)
        )
    }
}
