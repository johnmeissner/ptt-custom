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
import android.bluetooth.BluetoothHeadset;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;

import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import java.util.UUID;

/**
 * Bluetooth push-to-talk support, owned by PttService (ported from the Radio Mumla fork):
 *
 * <ul>
 *   <li>Headset/media buttons as PTT, also with the screen off, via a MediaSession.</li>
 *   <li>Automatically route audio through a connected Bluetooth headset (SCO).</li>
 *   <li>"Zello-compatible" speaker mics and PTT buttons (Inrico B01/B02, BTECH BS-22,
 *       PTT-Z01 style buttons): BLE via {@link BlePttClient}, classic SPP via
 *       {@link SppPttClient} and HFP vendor events, decoded by {@link KnownPttProtocols}
 *       or by a learned press/release pattern (which takes precedence).</li>
 * </ul>
 */
public class BluetoothPttController implements BlePttClient.Listener {
    private static final String TAG = "BluetoothPtt";

    // Preference keys (also MDM restriction keys)
    public static final String PREF_AUTO_SCO = "bt_auto_sco";
    /** Open the headset voice link only while someone is talking (saves battery). */
    public static final String PREF_SCO_ON_DEMAND = "bt_sco_on_demand";
    private static final long SCO_IDLE_CLOSE_MS = 5000;
    public static final String PREF_MEDIA_BUTTON_PTT = "bt_media_button_ptt";
    public static final String PREF_MEDIA_BUTTON_MODE = "bt_media_button_mode"; // hold | toggle
    public static final String PREF_BLE_ENABLED = "ble_ptt_enabled";
    public static final String PREF_BLE_NAME = "ble_ptt_device_name";
    public static final String PREF_BLE_ADDRESS = "ble_ptt_address";
    public static final String PREF_BLE_CHAR = "ble_ptt_characteristic";
    public static final String PREF_BLE_PRESS = "ble_ptt_press_value";
    public static final String PREF_BLE_RELEASE = "ble_ptt_release_value";

    /** Default device names: BTECH BS-22, Inrico B01 / B02PTT-…, PTT-Z01 style buttons. */
    public static final String DEFAULT_BLE_NAME = "BS-22;B01;B02PTT;PTT-";
    public static final String MODE_HOLD = "hold";
    public static final String MODE_TOGGLE = "toggle";

    /** What the controller needs from the service. All calls happen on the main thread. */
    public interface Host {
        boolean isSessionConnected();

        void pttDown();

        void pttUp();

        void pttToggle();

        boolean isBluetoothScoOn();

        void startBluetoothSco();

        void stopBluetoothSco();

        /** Switch capture/playback to voice-communication/voice-call (needed for headsets). */
        void setVoiceCallAudio(boolean on);

        /** Whether the session currently plays/captures as a voice call. */
        boolean isVoiceCallAudio();
    }

    /**
     * True if a Bluetooth headset usable for calls is connected. Voice-call audio is only wanted
     * then: without a headset Android plays voice-call audio through the earpiece, so the app
     * uses normal (loudspeaker) audio instead.
     */
    public static boolean headsetAvailable(Context c) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                    if (isHeadsetType(d.getType())) return true;
                }
                return false;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                    if (isHeadsetType(d.getType())) return true;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private final Context mContext;
    private final Host mHost;
    private final SharedPreferences mPrefs;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final AudioManager mAudioManager;

    private MediaSession mMediaSession;
    private BlePttClient mBle;
    private SppPttClient mSpp;
    private BroadcastReceiver mVendorReceiver;
    private boolean mBlePressed; // shared pressed state for all external mic paths
    private Object mAudioDeviceCallback; // AudioDeviceCallback, API 23+
    private BroadcastReceiver mScoStateReceiver;
    private final java.util.Set<Integer> mTalkingSessions = new java.util.HashSet<>();
    private final Runnable mCloseIdleSco = this::closeOnDemandSco;

    public BluetoothPttController(Context context, Host host) {
        mContext = context;
        mHost = host;
        mPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        mAudioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
    }

    public static boolean isBluetoothPref(String key) {
        return key != null && (key.startsWith("bt_") || key.startsWith("ble_ptt_"));
    }

    /** Server session became usable. */
    public void onConnected() {
        mWarnedNoHeadset = false;
        registerScoStateReceiver();
        updateMediaSession();
        updateBle();
        updateAutoSco();
        syncCallAudio();
        maybeStartSco();
    }

    /**
     * Voice-call audio only while a Bluetooth headset can carry it: with "Use Bluetooth headset
     * audio" on and a headset connected, or while the Bluetooth voice link is up. Otherwise
     * normal audio, so sound comes out of the loudspeaker rather than the earpiece (Android's
     * route for voice-call audio with no headset), e.g. when the speaker mic disconnects.
     */
    private void syncCallAudio() {
        if (!mHost.isSessionConnected()) return;
        boolean want = mRoutedToHeadset
                || (mPrefs.getBoolean(PREF_AUTO_SCO, false) && findHeadset() != null);
        if (want != mHost.isVoiceCallAudio()) {
            Log.i(TAG, want ? "Bluetooth headset present: voice-call audio"
                    : "No Bluetooth headset: audio back to the loudspeaker");
            mHost.setVoiceCallAudio(want);
        }
    }

    private final Runnable mSyncCallAudio = this::syncCallAudio;

    /** Server session ended. */
    public void onDisconnected() {
        mHandler.removeCallbacks(mCloseIdleSco);
        mHandler.removeCallbacks(mSyncCallAudio);
        mTalkingSessions.clear();
        unregisterScoStateReceiver();
        releaseMediaSession();
        releaseAutoSco();
        releaseBle();
    }

    /** A bt_ / ble_ preference changed. */
    public void reconfigure() {
        if (!mHost.isSessionConnected()) {
            return;
        }
        releaseBle();
        onConnected();
    }

    public void release() {
        unregisterScoStateReceiver();
        releaseMediaSession();
        releaseBle();
        releaseAutoSco();
    }

    // ---- Media buttons ---------------------------------------------------------------

    private boolean isPttKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                return true;
            default:
                // Also honour the key chosen in Settings → Audio → PTT key.
                return keyCode == me.radiomesh.ptt.Prefs.integer(mContext, me.radiomesh.ptt.Prefs.TALK_KEY, -1)
                        && keyCode > 0;
        }
    }

    private void updateMediaSession() {
        boolean want = mPrefs.getBoolean(PREF_MEDIA_BUTTON_PTT, false);
        if (!want) {
            releaseMediaSession();
            return;
        }
        if (mMediaSession != null) {
            return;
        }
        mMediaSession = new MediaSession(mContext, "RadioPtt");
        mMediaSession.setCallback(new MediaSession.Callback() {
            @Override
            @SuppressWarnings("deprecation")
            public boolean onMediaButtonEvent(Intent intent) {
                KeyEvent ev = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ev == null || !isPttKey(ev.getKeyCode())) {
                    return super.onMediaButtonEvent(intent);
                }
                boolean toggle = MODE_TOGGLE.equals(
                        mPrefs.getString(PREF_MEDIA_BUTTON_MODE, MODE_TOGGLE));
                if (ev.getAction() == KeyEvent.ACTION_DOWN && ev.getRepeatCount() == 0) {
                    if (toggle) mHost.pttToggle();
                    else mHost.pttDown();
                } else if (ev.getAction() == KeyEvent.ACTION_UP && !toggle) {
                    mHost.pttUp();
                }
                return true;
            }
        }, mHandler);
        //noinspection deprecation (needed before API 26)
        mMediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mMediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                // "Playing" so the system routes media buttons to us rather than a music app.
                .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                .build());
        mMediaSession.setActive(true);
        Log.i(TAG, "Media button PTT active");
    }

    private void releaseMediaSession() {
        if (mMediaSession != null) {
            mMediaSession.setActive(false);
            mMediaSession.release();
            mMediaSession = null;
        }
    }

    // ---- Automatic Bluetooth headset audio (SCO) ------------------------------------

    static boolean isHeadsetType(int type) {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET);
    }

    /** Bluetooth headset usable for calls (classic HFP, or LE Audio on Android 12+), or null. */
    private AudioDeviceInfo findHeadset() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            for (AudioDeviceInfo d : mAudioManager.getAvailableCommunicationDevices()) {
                if (isHeadsetType(d.getType())) return d;
            }
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            for (AudioDeviceInfo d : mAudioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                if (isHeadsetType(d.getType())) return d;
            }
        }
        return null;
    }

    private boolean mRoutedToHeadset;
    private boolean mWarnedNoHeadset;

    private boolean onDemand() {
        return mPrefs.getBoolean(PREF_AUTO_SCO, false) && mPrefs.getBoolean(PREF_SCO_ON_DEMAND, false);
    }

    /**
     * A user's talk state changed (including our own). With on-demand headset audio, open the
     * link while anyone talks and close it after a short silence.
     */
    public void onTalkState(int session, boolean talking) {
        if (talking) mTalkingSessions.add(session);
        else mTalkingSessions.remove(session);
        if (!onDemand() || !mHost.isSessionConnected()) {
            return;
        }
        mHandler.removeCallbacks(mCloseIdleSco);
        if (!mTalkingSessions.isEmpty()) {
            openSco();
        } else if (mRoutedToHeadset) {
            mHandler.postDelayed(mCloseIdleSco, SCO_IDLE_CLOSE_MS);
        }
    }

    private void closeOnDemandSco() {
        if (!onDemand() || !mTalkingSessions.isEmpty() || !mRoutedToHeadset) return;
        Log.i(TAG, "Idle: closing Bluetooth voice link");
        stopHeadsetRouting();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                mHost.stopBluetoothSco();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void maybeStartSco() {
        if (!mPrefs.getBoolean(PREF_AUTO_SCO, false) || !mHost.isSessionConnected()) {
            return;
        }
        if (onDemand()) {
            // Only check that a headset exists (to warn early); open the link when audio starts.
            if (findHeadset() == null && !mWarnedNoHeadset) {
                mWarnedNoHeadset = true;
                android.widget.Toast.makeText(mContext, me.radiomesh.ptt.R.string.btNoHeadsetAudio,
                        android.widget.Toast.LENGTH_LONG).show();
            }
            return;
        }
        openSco();
    }

    private void openSco() {
        if (mRoutedToHeadset) {
            return;
        }
        try {
            AudioDeviceInfo headset = findHeadset();
            boolean legacyAvailable = Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                    && mAudioManager.isBluetoothScoAvailableOffCall();
            if (headset == null && !legacyAvailable) {
                Log.i(TAG, "No Bluetooth headset audio device available");
                if (!mWarnedNoHeadset) {
                    mWarnedNoHeadset = true;
                    android.widget.Toast.makeText(mContext, me.radiomesh.ptt.R.string.btNoHeadsetAudio,
                            android.widget.Toast.LENGTH_LONG).show();
                }
                return;
            }
            // Routing to a headset only applies in communication mode.
            mAudioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (mAudioManager.getCommunicationDevice() == null
                        || mAudioManager.getCommunicationDevice().getId() != headset.getId()) {
                    boolean ok = mAudioManager.setCommunicationDevice(headset);
                    Log.i(TAG, "Route audio to " + headset.getProductName() + ": " + ok);
                }
            } else if (!mHost.isBluetoothScoOn()) {
                Log.i(TAG, "Enabling Bluetooth SCO audio");
                mHost.startBluetoothSco();
                //noinspection deprecation
                mAudioManager.setBluetoothScoOn(true);
            }
            mRoutedToHeadset = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not enable Bluetooth audio", e);
        }
    }

    /**
     * Whenever the Bluetooth voice (SCO) link comes up, whether from "Use Bluetooth headset
     * audio" or the manual Bluetooth toggle, make the app's audio actually use it. Without this
     * Android 12+ opens the link (audible as a hiss in the headset) but keeps routing the
     * app's media-stream playback and MIC capture through the phone.
     */
    private void registerScoStateReceiver() {
        if (mScoStateReceiver != null) return;
        mScoStateReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (isInitialStickyBroadcast()) return; // stale state from before we registered
                int state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_ERROR);
                if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                    onScoConnected();
                } else if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                    onScoDisconnected();
                }
            }
        };
        ContextCompat.registerReceiver(mContext, mScoStateReceiver,
                new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                ContextCompat.RECEIVER_EXPORTED);
    }

    private void unregisterScoStateReceiver() {
        if (mScoStateReceiver != null) {
            try {
                mContext.unregisterReceiver(mScoStateReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mScoStateReceiver = null;
        }
        stopHeadsetRouting();
    }

    private void onScoConnected() {
        Log.i(TAG, "Bluetooth voice link up: routing app audio to headset");
        try {
            mAudioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioDeviceInfo headset = findHeadset();
                AudioDeviceInfo current = mAudioManager.getCommunicationDevice();
                if (headset != null && (current == null || current.getId() != headset.getId())) {
                    mAudioManager.setCommunicationDevice(headset);
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, e);
        }
        mRoutedToHeadset = true;
        syncCallAudio();
    }

    private void onScoDisconnected() {
        if (!mRoutedToHeadset && !mHost.isVoiceCallAudio()) return;
        Log.i(TAG, "Bluetooth voice link down");
        stopHeadsetRouting();
    }

    private void stopHeadsetRouting() {
        if (mRoutedToHeadset) {
            mRoutedToHeadset = false;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    mAudioManager.clearCommunicationDevice();
                }
                mAudioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (RuntimeException e) {
                Log.w(TAG, e);
            }
        }
        // With "Use Bluetooth headset audio" and the headset still connected (on-demand link
        // closing when idle) this keeps voice-call audio, avoiding an audio reload each time.
        // Headset gone, or the manual link closed: back to the loudspeaker. The headset can
        // linger in the device list for a moment after it disconnects, so check again shortly.
        syncCallAudio();
        mHandler.removeCallbacks(mSyncCallAudio);
        mHandler.postDelayed(mSyncCallAudio, 1500);
    }

    private void updateAutoSco() {
        if (!mPrefs.getBoolean(PREF_AUTO_SCO, false)) {
            releaseAutoSco();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && mAudioDeviceCallback == null) {
            AudioDeviceCallback cb = new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                    for (AudioDeviceInfo d : added) {
                        if (isHeadsetType(d.getType())) {
                            // Give the headset a moment to finish connecting.
                            mHandler.postDelayed(() -> {
                                syncCallAudio();
                                maybeStartSco();
                            }, 1500);
                            return;
                        }
                    }
                }

                @Override
                public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                    for (AudioDeviceInfo d : removed) {
                        if (isHeadsetType(d.getType())) {
                            Log.i(TAG, "Bluetooth headset disconnected");
                            stopHeadsetRouting();
                            return;
                        }
                    }
                }
            };
            mAudioManager.registerAudioDeviceCallback(cb, mHandler);
            mAudioDeviceCallback = cb;
        }
    }

    private void releaseAutoSco() {
        stopHeadsetRouting();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && mAudioDeviceCallback != null) {
            mAudioManager.unregisterAudioDeviceCallback((AudioDeviceCallback) mAudioDeviceCallback);
        }
        mAudioDeviceCallback = null;
    }

    // ---- BLE speaker mic ---------------------------------------------------------------

    private void updateBle() {
        if (!mPrefs.getBoolean(PREF_BLE_ENABLED, false)) {
            releaseBle();
            return;
        }
        if (mBle != null) {
            return;
        }
        String names = mPrefs.getString(PREF_BLE_NAME, DEFAULT_BLE_NAME);
        mBle = new BlePttClient(mContext, names, mPrefs.getString(PREF_BLE_ADDRESS, ""), this);
        mBle.start();
        // Inrico mics also report PTT over classic serial and as HFP vendor events.
        mSpp = new SppPttClient(mContext, names, this::externalPtt);
        mSpp.start();
        registerVendorReceiver();
    }

    private void registerVendorReceiver() {
        if (mVendorReceiver != null) return;
        mVendorReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Boolean down = KnownPttProtocols.decodeVendorHeadsetEvent(intent);
                if (down != null) externalPtt(down);
            }
        };
        IntentFilter f = new IntentFilter(BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT);
        f.addCategory(KnownPttProtocols.xeventCategory());
        try {
            // System broadcast from the Bluetooth stack.
            ContextCompat.registerReceiver(mContext, mVendorReceiver, f, ContextCompat.RECEIVER_EXPORTED);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not register for headset vendor events", e);
            mVendorReceiver = null;
        }
    }

    /** BLE delivers PTT for this mic, so stop probing it over classic serial (saves battery). */
    private void stopSppProbing() {
        if (mSpp != null) {
            Log.i(TAG, "BLE PTT works; stopping serial (SPP) probing");
            mSpp.stop();
            mSpp = null;
        }
    }

    /** PTT state from any external mic path; de-duplicated across paths. */
    private void externalPtt(boolean down) {
        if (down && !mBlePressed) {
            mBlePressed = true;
            mHost.pttDown();
        } else if (!down && mBlePressed) {
            mBlePressed = false;
            mHost.pttUp();
        }
    }

    private void releaseBle() {
        if (mBle != null) {
            mBle.stop();
            mBle = null;
        }
        if (mSpp != null) {
            mSpp.stop();
            mSpp = null;
        }
        if (mVendorReceiver != null) {
            try {
                mContext.unregisterReceiver(mVendorReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            mVendorReceiver = null;
        }
        if (mBlePressed) {
            mBlePressed = false;
            mHost.pttUp();
        }
    }

    @Override
    public void onStatus(String status) {
        Log.i(TAG, "BLE: " + status);
    }

    @Override
    public void onReady(BluetoothDevice device) {
        // Remember the device so we connect directly next time.
        if (mPrefs.getString(PREF_BLE_ADDRESS, "").isEmpty()) {
            mPrefs.edit().putString(PREF_BLE_ADDRESS, device.getAddress()).apply();
        }
    }

    @Override
    public void onNotification(UUID characteristic, byte[] value) {
        String wantChar = mPrefs.getString(PREF_BLE_CHAR, "").trim();
        if (wantChar.isEmpty()) {
            // Nothing learned: use the built-in protocols (Inrico, Zello-style buttons).
            Boolean down = KnownPttProtocols.decodeBle(characteristic, value);
            if (down != null) {
                stopSppProbing();
                externalPtt(down);
            }
            return;
        }
        if (!characteristic.toString().equalsIgnoreCase(wantChar)) {
            return;
        }
        String press = mPrefs.getString(PREF_BLE_PRESS, "");
        String release = mPrefs.getString(PREF_BLE_RELEASE, "");
        if (BlePttClient.matches(press, value)) {
            stopSppProbing();
            if (BlePttClient.normalizeHex(release).isEmpty()) {
                mHost.pttToggle(); // press-only device: each press toggles
            } else {
                externalPtt(true);
            }
        } else if (BlePttClient.matches(release, value)) {
            externalPtt(false);
        }
    }
}
