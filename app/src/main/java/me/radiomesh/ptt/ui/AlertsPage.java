/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

import java.util.List;

import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.alerts.AlertButton;
import me.radiomesh.ptt.alerts.AlertEntry;
import me.radiomesh.ptt.alerts.AlertMessage;
import me.radiomesh.ptt.service.PttService;

/**
 * The Alerts tab: preset message buttons (MDM {@code alert_buttons}), a custom message box and
 * the recent message history.
 */
final class AlertsPage {
    interface ServiceSource {
        PttService service();
    }

    private final Activity mActivity;
    private final ServiceSource mSource;
    private final TextView mTarget;
    private final LinearLayout mButtons;
    private final TextView mButtonsEmpty;
    private final MaterialButton mEdit;
    private final View mCustom;
    private final TextInputEditText mText;
    private final MaterialButtonToggleGroup mLevel;
    private final MaterialButton mSend;
    private final LinearLayout mHistory;
    private final TextView mHistoryEmpty;
    private List<AlertButton> mPresets;
    private int mHistorySig;
    private boolean mOnline;

    AlertsPage(Activity activity, View root, ServiceSource source) {
        mActivity = activity;
        mSource = source;
        mTarget = root.findViewById(R.id.alertsTarget);
        mButtons = root.findViewById(R.id.alertsButtons);
        mButtonsEmpty = root.findViewById(R.id.alertsButtonsEmpty);
        mEdit = root.findViewById(R.id.alertsEdit);
        mEdit.setOnClickListener(v -> AlertButtonsEditor.showList(mActivity, this::reloadPresets));
        mCustom = root.findViewById(R.id.alertsCustom);
        mText = root.findViewById(R.id.alertsText);
        mLevel = root.findViewById(R.id.alertsLevel);
        mSend = root.findViewById(R.id.alertsSend);
        mHistory = root.findViewById(R.id.alertsHistory);
        mHistoryEmpty = root.findViewById(R.id.alertsHistoryEmpty);
        mLevel.check(R.id.levelNotice);
        mLevel.addOnButtonCheckedListener((g, id, checked) -> styleLevelButtons());
        mSend.setOnClickListener(v -> sendCustom());
        mText.setOnEditorActionListener((v, actionId, e) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendCustom();
                return true;
            }
            return false;
        });
        reloadConfig();
    }

    /** Re-reads the MDM buttons and custom-message settings. */
    void reloadConfig() {
        reloadPresets();
        boolean free = Prefs.bool(mActivity, Prefs.ALERT_FREE_TEXT, true);
        mCustom.setVisibility(free ? View.VISIBLE : View.GONE);
        String fixed = Prefs.string(mActivity, Prefs.ALERT_FREE_TEXT_LEVEL, "choose");
        mLevel.setVisibility("choose".equals(fixed) ? View.VISIBLE : View.GONE);
        styleLevelButtons();
    }

    private void reloadPresets() {
        mPresets = AlertButton.load(mActivity);
        boolean managed = AlertButton.isManaged(mActivity);
        mEdit.setVisibility(managed ? View.GONE : View.VISIBLE);
        mButtonsEmpty.setText(managed ? R.string.alertsNoButtons : R.string.alertsEditEmpty);
        buildPresetButtons();
    }

    private AlertMessage.Level customLevel() {
        String fixed = Prefs.string(mActivity, Prefs.ALERT_FREE_TEXT_LEVEL, "choose");
        if (!"choose".equals(fixed)) return AlertMessage.Level.parse(fixed, AlertMessage.Level.NOTICE);
        int id = mLevel.getCheckedButtonId();
        if (id == R.id.levelAlarm) return AlertMessage.Level.ALARM;
        if (id == R.id.levelText) return AlertMessage.Level.TEXT;
        return AlertMessage.Level.NOTICE;
    }

    private static int levelColor(Context c, AlertMessage.Level level) {
        switch (level) {
            case ALARM:
                return ContextCompat.getColor(c, R.color.tx);
            case NOTICE:
                return ContextCompat.getColor(c, R.color.accentDark);
            default:
                return ContextCompat.getColor(c, R.color.surfaceHigh);
        }
    }

    private void styleLevelButtons() {
        int[] ids = {R.id.levelAlarm, R.id.levelNotice, R.id.levelText};
        AlertMessage.Level[] levels = {AlertMessage.Level.ALARM, AlertMessage.Level.NOTICE, AlertMessage.Level.TEXT};
        for (int i = 0; i < ids.length; i++) {
            MaterialButton b = mActivity.findViewById(ids[i]);
            if (b == null) continue;
            boolean on = mLevel.getCheckedButtonId() == ids[i];
            int color = levelColor(mActivity, levels[i]);
            b.setBackgroundTintList(ColorStateList.valueOf(on ? color : 0x00000000));
            b.setTextColor(on ? 0xFFFFFFFF : ContextCompat.getColor(mActivity, R.color.textSecondary));
            b.setStrokeColor(ColorStateList.valueOf(on ? color : ContextCompat.getColor(mActivity, R.color.divider)));
        }
        AlertMessage.Level l = customLevel();
        mSend.setBackgroundTintList(ColorStateList.valueOf(l == AlertMessage.Level.TEXT
                ? ContextCompat.getColor(mActivity, R.color.accent) : levelColor(mActivity, l)));
        mSend.setTextColor(l == AlertMessage.Level.TEXT ? 0xFF1A0F00 : 0xFFFFFFFF);
        mSend.setIconTint(ColorStateList.valueOf(l == AlertMessage.Level.TEXT ? 0xFF1A0F00 : 0xFFFFFFFF));
    }

    private void buildPresetButtons() {
        mButtons.removeAllViews();
        mButtonsEmpty.setVisibility(mPresets.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inf = LayoutInflater.from(mActivity);
        LinearLayout row = null;
        for (int i = 0; i < mPresets.size(); i++) {
            if (i % 2 == 0) {
                row = new LinearLayout(mActivity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setBaselineAligned(false); // two-line labels would otherwise stagger the buttons
                mButtons.addView(row, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            }
            AlertButton preset = mPresets.get(i);
            MaterialButton b = (MaterialButton) inf.inflate(R.layout.item_alert_preset, row, false);
            String label = preset.label;
            if (AlertButton.TARGET_ALL.equalsIgnoreCase(preset.target)) {
                label += "\n" + mActivity.getString(R.string.alertToTarget, mActivity.getString(R.string.alertTargetAll));
            } else if (!TextUtils.isEmpty(preset.target)) {
                label += "\n" + mActivity.getString(R.string.alertToTarget, preset.target);
            }
            b.setText(label);
            b.setBackgroundTintList(ColorStateList.valueOf(levelColor(mActivity, preset.level)));
            if (preset.level == AlertMessage.Level.ALARM) b.setIconResource(R.drawable.ic_alert);
            else if (preset.level == AlertMessage.Level.NOTICE) b.setIconResource(R.drawable.ic_campaign);
            else b.setIconResource(R.drawable.ic_chat);
            b.setOnClickListener(v -> onPreset(preset));
            if (!AlertButton.isManaged(mActivity)) {
                final int index = i;
                b.setOnLongClickListener(v -> {
                    AlertButtonsEditor.editOne(mActivity, index, this::reloadPresets);
                    return true;
                });
            }
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) b.getLayoutParams();
            lp.height = LinearLayout.LayoutParams.MATCH_PARENT; // same height as its neighbour
            row.addView(b, lp);
        }
        if (row != null && row.getChildCount() == 1) { // keep the last button half width
            // Alone in its row, MATCH_PARENT would size the button to the 1px spacer.
            row.getChildAt(0).getLayoutParams().height = LinearLayout.LayoutParams.WRAP_CONTENT;
            View spacer = new View(mActivity);
            row.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        }
        setButtonsEnabled(mOnline);
    }

    private void setButtonsEnabled(boolean on) {
        for (int r = 0; r < mButtons.getChildCount(); r++) {
            LinearLayout row = (LinearLayout) mButtons.getChildAt(r);
            for (int c = 0; c < row.getChildCount(); c++) {
                View v = row.getChildAt(c);
                v.setEnabled(on);
                v.setAlpha(on ? 1f : 0.45f);
            }
        }
        mSend.setEnabled(on);
    }

    private String targetName(String target) {
        if (AlertButton.TARGET_ALL.equalsIgnoreCase(target)) return mActivity.getString(R.string.alertTargetAll);
        if (!TextUtils.isEmpty(target)) return target;
        PttService s = mSource.service();
        PttService.Talkgroup tg = s != null ? s.getCurrentTalkgroup() : null;
        return tg != null ? tg.name : "—";
    }

    private void onPreset(AlertButton preset) {
        if (preset.confirm) {
            new MaterialAlertDialogBuilder(mActivity)
                    .setTitle(mActivity.getString(preset.level == AlertMessage.Level.ALARM
                            ? R.string.alertConfirmAlarm : R.string.alertConfirmSend, targetName(preset.target)))
                    .setMessage(preset.text)
                    .setPositiveButton(R.string.alertsSend, (d, w) -> send(preset.text, preset.level, preset.target))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } else {
            send(preset.text, preset.level, preset.target);
        }
    }

    private void sendCustom() {
        CharSequence cs = mText.getText();
        String text = cs == null ? "" : cs.toString().trim();
        if (text.isEmpty()) {
            mText.setError(mActivity.getString(R.string.alertsTypeFirst));
            return;
        }
        AlertMessage.Level level = customLevel();
        Runnable go = () -> {
            if (send(text, level, AlertButton.TARGET_CURRENT)) {
                mText.setText("");
                InputMethodManager imm = (InputMethodManager) mActivity.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.hideSoftInputFromWindow(mText.getWindowToken(), 0);
            }
        };
        if (level == AlertMessage.Level.ALARM) {
            new MaterialAlertDialogBuilder(mActivity)
                    .setTitle(mActivity.getString(R.string.alertConfirmAlarm, targetName(AlertButton.TARGET_CURRENT)))
                    .setMessage(text)
                    .setPositiveButton(R.string.alertsSend, (d, w) -> go.run())
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        } else {
            go.run();
        }
    }

    private boolean send(String text, AlertMessage.Level level, String target) {
        PttService s = mSource.service();
        if (s == null) return false;
        PttService.AlertResult r = s.sendAlert(text, level, target);
        switch (r) {
            case SENT:
                Toast.makeText(mActivity, mActivity.getString(R.string.messageSent, targetName(target)),
                        Toast.LENGTH_SHORT).show();
                return true;
            case TOO_SOON:
                Toast.makeText(mActivity, R.string.alertTooSoon, Toast.LENGTH_SHORT).show();
                break;
            case OFFLINE:
                Toast.makeText(mActivity, R.string.alertOffline, Toast.LENGTH_SHORT).show();
                break;
            case NO_TARGET:
                Toast.makeText(mActivity, mActivity.getString(R.string.alertNoTarget, target), Toast.LENGTH_LONG).show();
                break;
            default:
                Toast.makeText(mActivity, R.string.alertFailed, Toast.LENGTH_SHORT).show();
        }
        return false;
    }

    void render(PttService s, boolean online) {
        if (online != mOnline) {
            mOnline = online;
            setButtonsEnabled(online);
        }
        mTarget.setText(online ? targetName(AlertButton.TARGET_CURRENT) : mActivity.getString(R.string.stateOffline));
        List<AlertEntry> history = s != null ? s.getHistory() : java.util.Collections.emptyList();
        int sig = history.size() * 31 + (history.isEmpty() ? 0 : System.identityHashCode(history.get(0)));
        if (sig != mHistorySig) {
            mHistorySig = sig;
            renderHistory(history);
        }
    }

    /** Refreshes relative times without rebuilding. */
    void tick() {
        PttService s = mSource.service();
        if (s != null) renderHistory(s.getHistory());
    }

    private void renderHistory(List<AlertEntry> history) {
        mHistory.removeAllViews();
        mHistoryEmpty.setVisibility(history.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inf = LayoutInflater.from(mActivity);
        long now = System.currentTimeMillis();
        for (AlertEntry e : history) {
            View row = inf.inflate(R.layout.item_message, mHistory, false);
            int color = e.level == AlertMessage.Level.ALARM ? ContextCompat.getColor(mActivity, R.color.tx)
                    : e.level == AlertMessage.Level.NOTICE ? ContextCompat.getColor(mActivity, R.color.accent)
                    : ContextCompat.getColor(mActivity, R.color.offline);
            row.findViewById(R.id.msgBar).setBackgroundColor(color);
            String tag = e.level == AlertMessage.Level.ALARM ? "🚨 "
                    : e.level == AlertMessage.Level.NOTICE ? "📢 " : "";
            String who = e.outgoing ? mActivity.getString(R.string.historyYouTo, e.talkgroup) :
                    (e.talkgroup != null ? e.from + " · " + e.talkgroup : e.from);
            CharSequence ago = DateUtils.getRelativeTimeSpanString(e.time, now, DateUtils.MINUTE_IN_MILLIS,
                    DateUtils.FORMAT_ABBREV_RELATIVE);
            String when = DateUtils.formatDateTime(mActivity, e.time, DateUtils.FORMAT_SHOW_TIME);
            ((TextView) row.findViewById(R.id.msgMeta)).setText(tag + who + " · " + when + " (" + ago + ")");
            TextView text = row.findViewById(R.id.msgText);
            text.setText(TextUtils.isEmpty(e.text) ? mActivity.getString(R.string.alertNoText) : e.text);
            if (e.level == AlertMessage.Level.ALARM) text.setTextColor(ContextCompat.getColor(mActivity, R.color.alertText));
            mHistory.addView(row);
        }
    }
}
