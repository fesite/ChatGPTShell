package com.fesit.chatgptshell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Insets;
import android.os.Build;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

final class EdgeToEdge {
    private EdgeToEdge() {
    }

    static void apply(Activity activity, View root, boolean handleIme) {
        Window window = activity.getWindow();
        int surface = activity.getColor(R.color.surface);

        if (Build.VERSION.SDK_INT >= 35) {
            window.setDecorFitsSystemWindows(false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            window.setNavigationBarContrastEnforced(false);
            setLightSystemBars(window);

            root.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int bottom = bars.bottom;
                if (handleIme) {
                    bottom = Math.max(bottom, insets.getInsets(WindowInsets.Type.ime()).bottom);
                }
                view.setPadding(bars.left, bars.top, bars.right, bottom);
                return insets;
            });
            root.requestApplyInsets();
            return;
        }

        window.setStatusBarColor(surface);
        window.setNavigationBarColor(surface);
        if (Build.VERSION.SDK_INT >= 30) {
            setLightSystemBars(window);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() | flags);
        }
    }

    private static void setLightSystemBars(Window window) {
        if (Build.VERSION.SDK_INT < 30) {
            return;
        }
        WindowInsetsController controller = window.getInsetsController();
        if (controller == null) {
            return;
        }
        int appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(appearance, appearance);
    }
}
