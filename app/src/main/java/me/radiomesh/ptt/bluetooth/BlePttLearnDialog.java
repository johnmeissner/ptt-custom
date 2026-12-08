/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package me.radiomesh.ptt.bluetooth;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.PreferenceManager;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import me.radiomesh.ptt.R;

/**
 * Records which BLE characteristic/value the speaker mic sends for PTT press and release.
 *
 * Flow: connect → settle (characteristics that notify on their own, e.g. battery, are ignored) →
 * "press and hold" → first notification = press → "release" → next differing value on the same
 * characteristic = release. Every notification is shown in a raw log, which is also useful for
 * reporting a device's protocol.
 */
public final class BlePttLearnDialog implements BlePttClient.Listener {
    private static final long SETTLE_MS = 2500;
    private static final long RELEASE_TIMEOUT_MS = 6000;

    private enum Step { CONNECTING, SETTLING, PRESS, RELEASE, DONE }

    private final Context mContext;
    private final SharedPreferences mPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mOnSaved;
    private final Set<UUID> mNoisy = new HashSet<>();

    private BlePttClient mClient;
    private AlertDialog mDialog;
    private TextView mPrompt;
    private TextView mLog;
    private Step mStep = Step.CONNECTING;
    private String mAddress = "";
    private UUID mChar;
    private String mPress;
    private String mRelease;

    private BlePttLearnDialog(Context context, Runnable onSaved) {
        mContext = context;
        mPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        mOnSaved = onSaved;
    }

    public static void show(Context context, Runnable onSaved) {
        new BlePttLearnDialog(context, onSaved).show();
    }

    private void show() {
        int pad = (int) (20 * mContext.getResources().getDisplayMetrics().density);
        LinearLayout layout = new LinearLayout(mContext);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(pad, pad / 2, pad, 0);
        mPrompt = new TextView(mContext);
        mPrompt.setTextSize(18);
        layout.addView(mPrompt);
        mLog = new TextView(mContext);
        mLog.setTypeface(Typeface.MONOSPACE);
        mLog.setTextSize(11);
        mLog.setMaxLines(10);
        mLog.setVerticalScrollBarEnabled(true);
        mLog.setMovementMethod(new ScrollingMovementMethod());
        mLog.setPadding(0, pad / 2, 0, 0);
        layout.addView(mLog, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mDialog = new MaterialAlertDialogBuilder(mContext)
                .setTitle(R.string.blePttLearnTitle)
                .setView(layout)
                .setPositiveButton(R.string.save, null)
                .setNeutralButton(R.string.blePttLearnRetry, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> {
                    mHandler.removeCallbacksAndMessages(null);
                    if (mClient != null) mClient.stop();
                })
                .create();
        mDialog.setOnShowListener(d -> {
            Button save = mDialog.getButton(AlertDialog.BUTTON_POSITIVE);
            save.setEnabled(false);
            save.setOnClickListener(v -> save());
            mDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> restart());
            restart();
        });
        mDialog.show();
    }

    private void setStep(Step step, int promptRes) {
        mStep = step;
        mPrompt.setText(promptRes);
        mDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setEnabled(mPress != null && (step == Step.DONE || step == Step.RELEASE));
    }

    private void restart() {
        mHandler.removeCallbacksAndMessages(null);
        if (mClient != null) mClient.stop();
        mNoisy.clear();
        mChar = null;
        mPress = null;
        mRelease = null;
        mLog.setText("");
        setStep(Step.CONNECTING, R.string.blePttLearnConnecting);
        // Search by name only, so a wrong saved address can be corrected by re-learning.
        mClient = new BlePttClient(mContext,
                mPrefs.getString(BluetoothPttController.PREF_BLE_NAME, BluetoothPttController.DEFAULT_BLE_NAME),
                null, this);
        mClient.start();
    }

    private void log(String line) {
        mLog.append(line + "\n");
    }

    @Override
    public void onStatus(String status) {
        log("· " + status);
    }

    @Override
    public void onReady(BluetoothDevice device) {
        mAddress = device.getAddress();
        setStep(Step.SETTLING, R.string.blePttLearnWait);
        mHandler.postDelayed(() -> setStep(Step.PRESS, R.string.blePttLearnPress), SETTLE_MS);
    }

    @Override
    public void onNotification(UUID characteristic, byte[] value) {
        String hex = BlePttClient.toHex(value);
        Boolean known = KnownPttProtocols.decodeBle(characteristic, value);
        log(shortUuid(characteristic) + "  " + hex
                + (known == null ? "" : known ? "  ← built-in: PTT down" : "  ← built-in: PTT up"));
        switch (mStep) {
            case SETTLING:
                mNoisy.add(characteristic); // sends data without user action: not the PTT
                break;
            case PRESS:
                if (mNoisy.contains(characteristic)) break;
                mChar = characteristic;
                mPress = hex;
                setStep(Step.RELEASE, R.string.blePttLearnRelease);
                mHandler.postDelayed(() -> {
                    if (mStep == Step.RELEASE) {
                        setStep(Step.DONE, R.string.blePttLearnPressOnly);
                    }
                }, RELEASE_TIMEOUT_MS);
                break;
            case RELEASE:
                if (characteristic.equals(mChar) && !hex.equals(mPress)) {
                    mRelease = hex;
                    mHandler.removeCallbacksAndMessages(null);
                    setStep(Step.DONE, R.string.blePttLearnDone);
                }
                break;
            default:
                break;
        }
    }

    private static String shortUuid(UUID u) {
        String s = u.toString();
        // Standard 16-bit UUIDs: show just the 4 significant hex digits.
        return s.endsWith("-0000-1000-8000-00805f9b34fb") ? s.substring(4, 8) : s;
    }

    private void save() {
        if (mChar == null || mPress == null) return;
        mPrefs.edit()
                .putString(BluetoothPttController.PREF_BLE_ADDRESS, mAddress)
                .putString(BluetoothPttController.PREF_BLE_CHAR, mChar.toString())
                .putString(BluetoothPttController.PREF_BLE_PRESS, mPress)
                .putString(BluetoothPttController.PREF_BLE_RELEASE, mRelease == null ? "" : mRelease)
                .apply();
        Toast.makeText(mContext, R.string.blePttLearnSaved, Toast.LENGTH_SHORT).show();
        mDialog.dismiss();
        if (mOnSaved != null) mOnSaved.run();
    }
}
