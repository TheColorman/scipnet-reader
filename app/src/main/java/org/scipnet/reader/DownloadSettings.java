package org.scipnet.reader;

import android.content.Context;
import android.content.SharedPreferences;

record DownloadSettings(int depth, int parallelism, int cooldownSeconds) {
    static final int MAX_DEPTH = 5;
    static final int MAX_PARALLELISM = 4;
    static final int MAX_COOLDOWN_SECONDS = 60;

    DownloadSettings {
        depth = Math.max(0, Math.min(depth, MAX_DEPTH));
        parallelism = Math.max(1, Math.min(parallelism, MAX_PARALLELISM));
        cooldownSeconds = Math.max(0, Math.min(cooldownSeconds, MAX_COOLDOWN_SECONDS));
    }

    static DownloadSettings read(Context context) {
        SharedPreferences preferences = context.getSharedPreferences("download_settings", Context.MODE_PRIVATE);
        return new DownloadSettings(preferences.getInt("depth", 0), preferences.getInt("parallelism", 1),
                preferences.getInt("cooldown_seconds", 1));
    }

    void save(Context context) {
        context.getSharedPreferences("download_settings", Context.MODE_PRIVATE).edit()
                .putInt("depth", depth)
                .putInt("parallelism", parallelism)
                .putInt("cooldown_seconds", cooldownSeconds)
                .apply();
    }
}
