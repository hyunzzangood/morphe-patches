/*
 * Copyright 2026 Morphe.
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.music.patches.automix;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;

/**
 * Stores {@link SongFeatures} per video id, so AutoMix knows a song the next time it plays.
 * About 60 bytes per song.
 */
public final class FeatureCache {
    private static final String PREFERENCES_NAME = "morphe_automix_features";
    private static final int MAX_ENTRIES = 3000;
    private static final int PRUNE_TO_ENTRIES = 2000;

    @Nullable
    private static SharedPreferences preferences;

    private FeatureCache() {
    }

    @Nullable
    private static synchronized SharedPreferences preferences() {
        if (preferences == null) {
            Context context = Utils.getContext();
            if (context == null) return null;
            preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
        }
        return preferences;
    }

    @Nullable
    public static SongFeatures get(@Nullable String videoId) {
        if (videoId == null || videoId.isEmpty()) return null;
        SharedPreferences prefs = preferences();
        return prefs == null ? null : SongFeatures.deserialize(prefs.getString(videoId, null));
    }

    public static void put(String videoId, SongFeatures features) {
        SharedPreferences prefs = preferences();
        if (prefs == null) return;

        SongFeatures merged = features.mergedWith(get(videoId));
        prefs.edit().putString(videoId, merged.serialize()).apply();
        Logger.printInfo(() -> "AutoMix: learned " + videoId + " " + merged);

        if (prefs.getAll().size() > MAX_ENTRIES) prune(prefs);
    }

    private static void prune(SharedPreferences prefs) {
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            SongFeatures features = entry.getValue() instanceof String
                    ? SongFeatures.deserialize((String) entry.getValue())
                    : null;
            entries.add(new AbstractMap.SimpleEntry<>(entry.getKey(),
                    features == null ? 0L : features.savedAtSec));
        }
        entries.sort(Map.Entry.comparingByValue());

        SharedPreferences.Editor editor = prefs.edit();
        for (int i = 0; i < entries.size() - PRUNE_TO_ENTRIES; i++) {
            editor.remove(entries.get(i).getKey());
        }
        editor.apply();
    }
}
