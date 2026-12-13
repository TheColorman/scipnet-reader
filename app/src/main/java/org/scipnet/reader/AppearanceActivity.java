package org.scipnet.reader;

import android.app.Activity;
import android.content.Context;

abstract class AppearanceActivity extends Activity {
    private int appearance;

    @Override
    protected void attachBaseContext(Context base) {
        appearance = Appearance.read(base);
        super.attachBaseContext(Appearance.wrap(base, appearance));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // A stopped activity may have been created before the setting changed.
        if (appearance != Appearance.read(this)) {
            recreate();
        }
    }
}
