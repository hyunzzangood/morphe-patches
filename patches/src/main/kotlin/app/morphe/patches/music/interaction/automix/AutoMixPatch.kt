/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.automix

import app.morphe.patcher.patch.patch
import app.morphe.patches.music.interaction.crossfade.crossfadePatch
import app.morphe.patches.music.misc.audiosink.audioSinkHookPatch
import app.morphe.patches.music.misc.extension.sharedExtensionPatch
import app.morphe.patches.music.misc.settings.PreferenceScreen
import app.morphe.patches.music.misc.settings.settingsPatch
import app.morphe.patches.music.shared.Constants.COMPATIBILITY_YOUTUBE_MUSIC
import app.morphe.patches.music.video.information.musicVideoInformationPatch
import app.morphe.patches.shared.misc.settings.preference.SwitchPreference

@Suppress("unused")
val autoMixPatch = patch(
    name = "AutoMix",
    description = "Adds AutoMix, which analyzes the playing audio so Crossfade starts at the outro " +
            "or the trailing silence of a song, with a blend length that fits it.",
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
            SwitchPreference("morphe_music_automix_smart_crossfade", summary = true),
            SwitchPreference("morphe_music_automix_bass_swap", summary = true),
            SwitchPreference("morphe_music_automix_tempo_match", summary = true),
            SwitchPreference("morphe_music_automix_meter", summary = true)
        )
    }
}
