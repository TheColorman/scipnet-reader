package org.scipnet.reader;

import android.os.Bundle;
import android.test.ActivityInstrumentationTestCase2;

import java.lang.reflect.Field;

public class ReaderGateRestorationTest extends ActivityInstrumentationTestCase2<ArticleActivity> {
    public ReaderGateRestorationTest() {
        super(ArticleActivity.class);
    }

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        setActivityIntent(ArticleActivity.intent(getInstrumentation().getTargetContext(),
                "scp-173", "SCP-173"));
    }

    public void testPendingGatePositionSurvivesRepeatedStateSaves() throws Throwable {
        ArticleActivity activity = getActivity();
        Field pending = ArticleActivity.class.getDeclaredField("restoredScrollY");
        Field restored = ArticleActivity.class.getDeclaredField("scrollRestored");
        Field gate = ArticleActivity.class.getDeclaredField("awaitingGate");
        pending.setAccessible(true);
        restored.setAccessible(true);
        gate.setAccessible(true);
        runTestOnUiThread(() -> {
            try {
                pending.setInt(activity, 900);
                restored.setBoolean(activity, false);
                gate.setBoolean(activity, true);
                Bundle first = new Bundle();
                activity.onSaveInstanceState(first);
                assertEquals(900, first.getInt("reader_scroll_y"));
                // Model a second recreation before the warning has been continued.
                pending.setInt(activity, first.getInt("reader_scroll_y"));
                Bundle second = new Bundle();
                activity.onSaveInstanceState(second);
                assertEquals(900, second.getInt("reader_scroll_y"));
            } catch (IllegalAccessException exception) {
                throw new AssertionError(exception);
            }
        });
    }
}
