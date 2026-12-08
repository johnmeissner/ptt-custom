/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.view.View;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

/** Pads a screen's root view for the system bars (Android 15+ always draws edge-to-edge). */
final class Insets {
    private Insets() {
    }

    static void apply(View root) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets b = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            // Keep text fields above the keyboard (Alerts tab).
            int ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom;
            v.setPadding(b.left, b.top, b.right, Math.max(b.bottom, ime));
            return WindowInsetsCompat.CONSUMED;
        });
    }
}
