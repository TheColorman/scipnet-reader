package org.scipnet.reader;

import android.graphics.Insets;
import android.view.View;
import android.view.WindowInsets;

final class ScreenInsets {
    private ScreenInsets() {}

    static void applyTo(View screen) {
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets safeArea = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
            return WindowInsets.CONSUMED;
        });
    }
}
