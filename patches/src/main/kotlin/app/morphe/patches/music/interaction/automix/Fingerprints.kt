/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.patches.music.interaction.automix

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

/**
 * Builds the queue that YouTube Music shows to media controllers such as Bluetooth and
 * Android Auto, from a window of its play queue that starts at the current song.
 * The first List.isEmpty call checks that window.
 */
internal object QueueWindowFingerprint : Fingerprint(
    returnType = "V",
    filters = listOf(
        methodCall(
            definingClass = "Ljava/util/List;",
            name = "isEmpty",
            returnType = "Z"
        )
    ),
    strings = listOf(
        string("BT metadata: Set playing queue item", StringComparisonType.STARTS_WITH)
    )
)
