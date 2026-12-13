package org.scipnet.reader;

import android.content.Context;
import android.content.res.Configuration;

final class Appearance {
    static final int SYSTEM = 0;
    static final int LIGHT = 1;
    static final int DARK = 2;
    private static final String PREFERENCES = "appearance";
    private static final String MODE = "mode";

    private Appearance() {}

    static int read(Context context) {
        int mode = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getInt(MODE, SYSTEM);
        return mode == LIGHT || mode == DARK ? mode : SYSTEM;
    }

    static void save(Context context, int mode) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putInt(MODE, mode).apply();
    }

    static Context wrap(Context context, int mode) {
        if (mode == SYSTEM) {
            return context;
        }
        Configuration override = new Configuration();
        override.uiMode = mode == DARK ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
        return context.createConfigurationContext(override);
    }

    static boolean isDark(Context context) {
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }
}
