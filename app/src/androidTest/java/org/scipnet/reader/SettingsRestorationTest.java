package org.scipnet.reader;

import android.app.AlertDialog;
import android.os.Bundle;
import android.test.ActivityInstrumentationTestCase2;
import android.widget.EditText;
import android.widget.RadioGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public class SettingsRestorationTest extends ActivityInstrumentationTestCase2<MainActivity> {
    public SettingsRestorationTest() {
        super(MainActivity.class);
    }

    public void testUnsavedSettingsSurviveInstanceStateWithoutBeingSaved() throws Throwable {
        MainActivity activity = getActivity();
        DownloadSettings original = DownloadSettings.read(activity);
        int originalAppearance = Appearance.read(activity);
        Method show = MainActivity.class.getDeclaredMethod("showSettings", Bundle.class);
        show.setAccessible(true);
        Field field = MainActivity.class.getDeclaredField("settingsDialog");
        field.setAccessible(true);
        runTestOnUiThread(() -> {
            try {
                show.invoke(activity, (Bundle) null);
                AlertDialog dialog = (AlertDialog) field.get(activity);
                ((EditText) dialog.findViewById(R.id.settings_depth)).setText("");
                ((EditText) dialog.findViewById(R.id.settings_parallelism)).setText("999");
                ((EditText) dialog.findViewById(R.id.settings_cooldown)).setText("17");
                ((RadioGroup) dialog.findViewById(R.id.settings_appearance)).check(R.id.appearance_dark);
                Bundle state = new Bundle();
                activity.onSaveInstanceState(state);
                dialog.dismiss();
                show.invoke(activity, state.getBundle("settings_state"));
                AlertDialog restored = (AlertDialog) field.get(activity);
                assertEquals("", ((EditText) restored.findViewById(R.id.settings_depth)).getText().toString());
                assertEquals("999", ((EditText) restored.findViewById(R.id.settings_parallelism)).getText().toString());
                assertEquals("17", ((EditText) restored.findViewById(R.id.settings_cooldown)).getText().toString());
                assertEquals(R.id.appearance_dark,
                        ((RadioGroup) restored.findViewById(R.id.settings_appearance)).getCheckedRadioButtonId());
                assertEquals(original, DownloadSettings.read(activity));
                assertEquals(originalAppearance, Appearance.read(activity));
                restored.dismiss();
            } catch (ReflectiveOperationException exception) {
                throw new AssertionError(exception);
            }
        });
    }
}
