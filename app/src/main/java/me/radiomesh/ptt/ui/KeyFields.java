/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PersistableBundle;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Toast;

import me.radiomesh.mesh.Keys;
import me.radiomesh.ptt.R;

/** The key field of the key dialogs: generate, copy (marked sensitive), show/hide. */
final class KeyFields {
    private KeyFields() {
    }

    static void bind(Activity a, View v, boolean editable) {
        EditText value = v.findViewById(R.id.keyValue);
        Button gen = v.findViewById(R.id.keyGenerate);
        Button copy = v.findViewById(R.id.keyCopy);
        Button show = v.findViewById(R.id.keyShow);
        setHidden(value, true);
        value.setEnabled(editable);
        gen.setVisibility(editable ? View.VISIBLE : View.GONE);
        gen.setOnClickListener(b -> {
            value.setText(Keys.generate());
            setHidden(value, false);
        });
        show.setOnClickListener(b -> setHidden(value, value.getTag() == null));
        copy.setVisibility(editable ? View.VISIBLE : View.GONE);
        copy.setOnClickListener(b -> {
            ClipboardManager cm = (ClipboardManager) a.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            ClipData clip = ClipData.newPlainText("key", value.getText().toString().trim());
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true); // keep it out of clipboard previews
            clip.getDescription().setExtras(extras);
            cm.setPrimaryClip(clip);
            Toast.makeText(a, R.string.keyCopied, Toast.LENGTH_SHORT).show();
        });
    }

    private static void setHidden(EditText e, boolean hidden) {
        e.setTag(hidden ? Boolean.TRUE : null);
        int sel = e.getSelectionEnd();
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | (hidden ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_MULTI_LINE));
        e.setTypeface(android.graphics.Typeface.MONOSPACE);
        if (sel >= 0) e.setSelection(Math.min(sel, e.getText().length()));
    }

    /** Checks a key text: an error string, or null when usable. */
    static String validate(Context c, String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return c.getString(R.string.keyEmpty);
        if (t.length() < 12 && !t.matches("(?i)[0-9a-f]{64}")) return c.getString(R.string.keyTooShort);
        return null;
    }
}
