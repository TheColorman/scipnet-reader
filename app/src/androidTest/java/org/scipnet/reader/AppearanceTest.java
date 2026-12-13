package org.scipnet.reader;

import android.content.Context;
import android.content.res.Configuration;
import android.test.ActivityInstrumentationTestCase2;
import android.util.TypedValue;

public class AppearanceTest extends ActivityInstrumentationTestCase2<MainActivity> {
    private int originalMode;

    public AppearanceTest() {
        super(MainActivity.class);
    }

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        originalMode = Appearance.read(getInstrumentation().getTargetContext());
    }

    @Override
    protected void tearDown() throws Exception {
        Appearance.save(getInstrumentation().getTargetContext(), originalMode);
        super.tearDown();
    }

    public void testLightActivityConfigurationAndTheme() {
        assertActivityAppearance(Appearance.LIGHT, false);
    }

    public void testDarkActivityConfigurationAndTheme() {
        assertActivityAppearance(Appearance.DARK, true);
    }

    public void testSystemActivityConfigurationAndTheme() {
        Context context = getInstrumentation().getTargetContext();
        boolean systemDark = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        assertActivityAppearance(Appearance.SYSTEM, systemDark);
    }

    private void assertActivityAppearance(int mode, boolean dark) {
        Appearance.save(getInstrumentation().getTargetContext(), mode);
        MainActivity activity = getActivity();
        assertEquals(dark, Appearance.isDark(activity));
        TypedValue value = new TypedValue();
        assertTrue(activity.getTheme().resolveAttribute(android.R.attr.isLightTheme, value, true));
        assertEquals(!dark, value.data != 0);
    }
}
