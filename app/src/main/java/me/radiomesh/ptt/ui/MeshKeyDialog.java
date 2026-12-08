/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import me.radiomesh.mesh.Keys;
import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.config.MeshSettings;

/** Shows / sets the mesh key. Phones with the same key form one mesh. */
final class MeshKeyDialog {
    private MeshKeyDialog() {
    }

    static void show(Activity a, Runnable onChanged) {
        boolean managed = MeshSettings.meshKeyManaged(a);
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_key, null);
        v.findViewById(R.id.keyName).setVisibility(View.GONE);
        v.findViewById(R.id.keyDefault).setVisibility(View.GONE);
        ((TextView) v.findViewById(R.id.keyHelp)).setText(managed ? R.string.meshKeyManaged : R.string.meshKeyHelp);
        EditText value = v.findViewById(R.id.keyValue);
        TextView info = v.findViewById(R.id.keyInfo);
        String current = MeshSettings.meshKeyText(a);
        if (current != null && !managed) value.setText(current);
        if (managed) value.setText("••••••••••••");
        KeyFields.bind(a, v, !managed);
        if (current != null) {
            new Thread(() -> {
                String id = MeshSettings.meshKeys(a).networkIdHex();
                a.runOnUiThread(() -> info.setText(a.getString(R.string.meshNetworkId, id)));
            }).start();
        }
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(a)
                .setTitle(R.string.meshKeyTitle)
                .setView(v)
                .setNegativeButton(managed ? android.R.string.ok : android.R.string.cancel, null);
        if (!managed) b.setPositiveButton(R.string.save, null);
        AlertDialog d = b.create();
        d.setOnShowListener(x -> {
            if (managed) return;
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
                String text = value.getText().toString().trim();
                String err = KeyFields.validate(a, text);
                if (err != null) {
                    value.setError(err);
                    return;
                }
                try {
                    Keys.parse(text, "mesh");
                } catch (IllegalArgumentException e) {
                    value.setError(e.getMessage());
                    return;
                }
                Prefs.get(a).edit().putString(Prefs.MESH_KEY, text).apply();
                d.dismiss();
                if (onChanged != null) onChanged.run();
            });
        });
        d.show();
    }
}
