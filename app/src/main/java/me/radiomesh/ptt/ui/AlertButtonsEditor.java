/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.List;

import me.radiomesh.ptt.R;
import me.radiomesh.ptt.alerts.AlertButton;
import me.radiomesh.ptt.alerts.AlertMessage;

/**
 * Lets the user add, change, reorder and delete the quick-message buttons when MDM doesn't set
 * {@code alert_buttons}. Changes are saved as they are made.
 */
final class AlertButtonsEditor {
    private final Activity mActivity;
    private final Runnable mOnChanged;
    private final List<AlertButton> mButtons;
    private LinearLayout mList;
    private TextView mEmpty;

    private AlertButtonsEditor(Activity activity, Runnable onChanged) {
        mActivity = activity;
        mOnChanged = onChanged;
        mButtons = new ArrayList<>(AlertButton.load(activity));
    }

    /** Shows the list of buttons. */
    static void showList(Activity activity, Runnable onChanged) {
        new AlertButtonsEditor(activity, onChanged).showList();
    }

    /** Opens the editor for one button directly (long-press on a quick-message button). */
    static void editOne(Activity activity, int index, Runnable onChanged) {
        AlertButtonsEditor e = new AlertButtonsEditor(activity, onChanged);
        if (index >= 0 && index < e.mButtons.size()) e.showEditor(index);
    }

    private void showList() {
        LayoutInflater inf = LayoutInflater.from(mActivity);
        LinearLayout root = new LinearLayout(mActivity);
        root.setOrientation(LinearLayout.VERTICAL);
        TextView hint = new TextView(mActivity);
        hint.setText(R.string.alertsEditHint);
        hint.setTextColor(ContextCompat.getColor(mActivity, R.color.textSecondary));
        int pad = dp(24);
        hint.setPadding(pad, dp(4), pad, dp(8));
        root.addView(hint);
        mEmpty = new TextView(mActivity);
        mEmpty.setText(R.string.alertsEditEmpty);
        mEmpty.setTextColor(ContextCompat.getColor(mActivity, R.color.textMuted));
        mEmpty.setPadding(pad, dp(8), pad, dp(8));
        root.addView(mEmpty);
        mList = new LinearLayout(mActivity);
        mList.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(mActivity);
        scroll.addView(mList);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        renderList(inf);

        AlertDialog d = new MaterialAlertDialogBuilder(mActivity)
                .setTitle(R.string.alertsEditTitle)
                .setView(root)
                .setPositiveButton(R.string.alertsDone, null)
                .setNegativeButton(R.string.alertsAdd, null)
                .setNeutralButton(R.string.alertsReset, null)
                .create();
        d.setOnShowListener(x -> {
            // Add and Reset keep the list open.
            d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> showEditor(-1));
            d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                    new MaterialAlertDialogBuilder(mActivity)
                            .setMessage(R.string.alertsResetConfirm)
                            .setPositiveButton(R.string.alertsReset, (dd, w) -> {
                                AlertButton.resetUser(mActivity);
                                mButtons.clear();
                                mButtons.addAll(AlertButton.load(mActivity));
                                changed(false);
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show());
        });
        d.show();
    }

    private void renderList(LayoutInflater inf) {
        if (mList == null) return;
        mList.removeAllViews();
        mEmpty.setVisibility(mButtons.isEmpty() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < mButtons.size(); i++) {
            final int index = i;
            AlertButton b = mButtons.get(i);
            View row = inf.inflate(R.layout.item_alert_edit_row, mList, false);
            row.findViewById(R.id.editRowBar).setBackgroundColor(levelColor(b.level));
            ((TextView) row.findViewById(R.id.editRowLabel)).setText(b.label);
            ((TextView) row.findViewById(R.id.editRowText)).setText(summary(b));
            row.findViewById(R.id.editRowBody).setOnClickListener(v -> showEditor(index));
            ImageButton up = row.findViewById(R.id.editRowUp);
            ImageButton down = row.findViewById(R.id.editRowDown);
            up.setEnabled(i > 0);
            up.setAlpha(i > 0 ? 1f : 0.25f);
            down.setEnabled(i < mButtons.size() - 1);
            down.setAlpha(i < mButtons.size() - 1 ? 1f : 0.25f);
            up.setOnClickListener(v -> move(index, -1));
            down.setOnClickListener(v -> move(index, 1));
            mList.addView(row);
        }
    }

    private String summary(AlertButton b) {
        String level = mActivity.getString(b.level == AlertMessage.Level.ALARM ? R.string.levelAlarm
                : b.level == AlertMessage.Level.NOTICE ? R.string.levelNotice : R.string.levelText);
        String to = AlertButton.TARGET_ALL.equalsIgnoreCase(b.target) ? mActivity.getString(R.string.alertTargetAll)
                : TextUtils.isEmpty(b.target) ? null : b.target;
        return level + (to != null ? " " + mActivity.getString(R.string.alertToTarget, to) : "") + " · " + b.text;
    }

    private int levelColor(AlertMessage.Level level) {
        return ContextCompat.getColor(mActivity, level == AlertMessage.Level.ALARM ? R.color.tx
                : level == AlertMessage.Level.NOTICE ? R.color.accent : R.color.offline);
    }

    private void move(int index, int delta) {
        int to = index + delta;
        if (to < 0 || to >= mButtons.size()) return;
        AlertButton b = mButtons.remove(index);
        mButtons.add(to, b);
        changed(true);
    }

    private void changed(boolean save) {
        if (save) AlertButton.saveUser(mActivity, mButtons);
        renderList(LayoutInflater.from(mActivity));
        if (mOnChanged != null) mOnChanged.run();
    }

    /** Editor for a button; index -1 adds a new one. */
    private void showEditor(int index) {
        AlertButton existing = index >= 0 ? mButtons.get(index) : null;
        View v = LayoutInflater.from(mActivity).inflate(R.layout.dialog_alert_button, null);
        TextInputLayout labelLayout = v.findViewById(R.id.abLabelLayout);
        TextInputLayout textLayout = v.findViewById(R.id.abTextLayout);
        TextInputEditText label = v.findViewById(R.id.abLabel);
        TextInputEditText text = v.findViewById(R.id.abText);
        RadioGroup level = v.findViewById(R.id.abLevel);
        RadioGroup target = v.findViewById(R.id.abTarget);
        EditText targetName = v.findViewById(R.id.abTargetName);
        MaterialSwitch confirm = v.findViewById(R.id.abConfirm);

        AlertMessage.Level lvl = existing != null ? existing.level : AlertMessage.Level.NOTICE;
        label.setText(existing != null ? existing.label : "");
        text.setText(existing != null ? existing.text : "");
        level.check(lvl == AlertMessage.Level.ALARM ? R.id.abLevelAlarm
                : lvl == AlertMessage.Level.NOTICE ? R.id.abLevelNotice : R.id.abLevelText);
        String t = existing != null ? existing.target : AlertButton.TARGET_CURRENT;
        if (AlertButton.TARGET_ALL.equalsIgnoreCase(t)) target.check(R.id.abTargetAll);
        else if (!TextUtils.isEmpty(t)) {
            target.check(R.id.abTargetNamed);
            targetName.setText(t);
        } else target.check(R.id.abTargetCurrent);
        targetName.setEnabled(target.getCheckedRadioButtonId() == R.id.abTargetNamed);
        target.setOnCheckedChangeListener((g, id) -> {
            targetName.setEnabled(id == R.id.abTargetNamed);
            if (id == R.id.abTargetNamed) targetName.requestFocus();
        });
        confirm.setChecked(existing != null ? existing.confirm : lvl == AlertMessage.Level.ALARM);
        // Alarms default to asking first; follow the type until the user touches the switch.
        final boolean[] confirmTouched = {existing != null};
        confirm.setOnClickListener(x -> confirmTouched[0] = true);
        level.setOnCheckedChangeListener((g, id) -> {
            if (!confirmTouched[0]) confirm.setChecked(id == R.id.abLevelAlarm);
        });

        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(mActivity)
                .setTitle(existing != null ? R.string.abEdit : R.string.abNew)
                .setView(v)
                .setPositiveButton(R.string.abSave, null)
                .setNegativeButton(android.R.string.cancel, null);
        if (existing != null) b.setNeutralButton(R.string.abDelete, null);
        AlertDialog d = b.create();
        d.setOnShowListener(x -> {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
                String msg = str(text);
                String lab = str(label);
                if (msg.isEmpty()) msg = lab;
                if (msg.isEmpty()) {
                    textLayout.setError(mActivity.getString(R.string.abNeedText));
                    return;
                }
                textLayout.setError(null);
                labelLayout.setError(null);
                String tgt;
                int tid = target.getCheckedRadioButtonId();
                if (tid == R.id.abTargetAll) tgt = AlertButton.TARGET_ALL;
                else if (tid == R.id.abTargetNamed) {
                    tgt = targetName.getText().toString().trim();
                    if (tgt.isEmpty()) {
                        targetName.setError(mActivity.getString(R.string.abNeedChannel));
                        return;
                    }
                } else tgt = AlertButton.TARGET_CURRENT;
                int lid = level.getCheckedRadioButtonId();
                AlertMessage.Level newLevel = lid == R.id.abLevelAlarm ? AlertMessage.Level.ALARM
                        : lid == R.id.abLevelText ? AlertMessage.Level.TEXT : AlertMessage.Level.NOTICE;
                AlertButton nb = new AlertButton(lab.isEmpty() ? msg : lab, msg, newLevel, tgt, confirm.isChecked());
                if (index >= 0) mButtons.set(index, nb);
                else mButtons.add(nb);
                changed(true);
                d.dismiss();
            });
            if (existing != null) {
                d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(btn ->
                        new MaterialAlertDialogBuilder(mActivity)
                                .setMessage(mActivity.getString(R.string.abDeleteConfirm, existing.label))
                                .setPositiveButton(R.string.abDelete, (dd, w) -> {
                                    mButtons.remove(index);
                                    changed(true);
                                    d.dismiss();
                                })
                                .setNegativeButton(android.R.string.cancel, null)
                                .show());
            }
        });
        d.show();
    }

    private static String str(TextInputEditText e) {
        CharSequence cs = e.getText();
        return cs == null ? "" : cs.toString().trim();
    }

    private int dp(int v) {
        return Math.round(v * mActivity.getResources().getDisplayMetrics().density);
    }
}
