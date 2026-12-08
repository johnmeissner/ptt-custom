/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import me.radiomesh.ptt.R;
import me.radiomesh.ptt.config.TalkgroupEntry;
import me.radiomesh.ptt.config.TalkgroupStore;
import me.radiomesh.ptt.managed.ManagedConfig;

/** Talkgroup list: add/edit/delete/reorder the user's own; MDM ones are read-only. */
final class TalkgroupsDialog {
    private TalkgroupsDialog() {
    }

    static void show(Activity a, Runnable onChanged) {
        List<TalkgroupEntry> all = TalkgroupStore.all(a);
        boolean canAdd = ManagedConfig.allowUserTalkgroups(a);
        List<String> labels = new ArrayList<>();
        for (TalkgroupEntry t : all) labels.add((t.managed ? "🔒 " : "") + t.name + (t.isDefault ? "  ★" : ""));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(a, R.layout.item_server, R.id.serverText, labels);
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(a)
                .setTitle(R.string.talkgroupsTitle)
                .setNegativeButton(R.string.close, null);
        if (all.isEmpty()) b.setMessage(canAdd ? R.string.talkgroupsEmptyAdd : R.string.talkgroupsEmptyManaged);
        else b.setAdapter(adapter, (d, which) -> {
            TalkgroupEntry t = all.get(which);
            if (t.managed) edit(a, t, onChanged);
            else actions(a, t, onChanged);
        });
        if (canAdd) b.setPositiveButton(R.string.tgAdd, (d, w) -> edit(a, null, onChanged));
        b.show();
    }

    private static void actions(Activity a, TalkgroupEntry t, Runnable onChanged) {
        new MaterialAlertDialogBuilder(a)
                .setTitle(t.name)
                .setItems(new CharSequence[]{a.getString(R.string.tgEdit), a.getString(R.string.alertsMoveUp),
                        a.getString(R.string.alertsMoveDown), a.getString(R.string.serverDelete)}, (d, which) -> {
                    switch (which) {
                        case 0:
                            edit(a, t, onChanged);
                            return;
                        case 1:
                        case 2:
                            TalkgroupStore.move(a, t.id, which == 1 ? -1 : 1);
                            break;
                        default:
                            TalkgroupStore.delete(a, t.id);
                    }
                    onChanged.run();
                    show(a, onChanged);
                })
                .show();
    }

    static void edit(Activity a, TalkgroupEntry existing, Runnable onChanged) {
        boolean readOnly = existing != null && existing.managed;
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_key, null);
        ((TextView) v.findViewById(R.id.keyHelp)).setText(readOnly ? R.string.tgManagedHelp : R.string.tgKeyHelp);
        EditText name = v.findViewById(R.id.keyName);
        EditText value = v.findViewById(R.id.keyValue);
        CheckBox def = v.findViewById(R.id.keyDefault);
        if (existing != null) {
            name.setText(existing.name);
            value.setText(readOnly ? "••••••••••••" : existing.key);
            def.setChecked(existing.isDefault);
        }
        name.setEnabled(!readOnly);
        def.setEnabled(!readOnly);
        KeyFields.bind(a, v, !readOnly);
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(a)
                .setTitle(existing == null ? R.string.tgAdd : readOnly ? R.string.tgView : R.string.tgEdit)
                .setView(v)
                .setNegativeButton(readOnly ? android.R.string.ok : android.R.string.cancel, null);
        if (!readOnly) b.setPositiveButton(R.string.save, null);
        AlertDialog d = b.create();
        d.setOnShowListener(x -> {
            if (readOnly) return;
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
                String n = name.getText().toString().trim();
                if (n.isEmpty()) {
                    name.setError(a.getString(R.string.tgNeedName));
                    return;
                }
                String k = value.getText().toString().trim();
                String err = KeyFields.validate(a, k);
                if (err != null) {
                    value.setError(err);
                    return;
                }
                TalkgroupEntry t = existing != null ? existing : new TalkgroupEntry();
                t.name = n;
                t.key = k;
                t.isDefault = def.isChecked();
                if (t.isDefault) {
                    for (TalkgroupEntry o : TalkgroupStore.userTalkgroups(a)) {
                        if (o.isDefault && o.id != t.id) {
                            o.isDefault = false;
                            TalkgroupStore.save(a, o);
                        }
                    }
                }
                TalkgroupStore.save(a, t);
                d.dismiss();
                onChanged.run();
            });
        });
        d.show();
    }
}
