/*
 * Mesh PTT
 *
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

package me.radiomesh.ptt.service;

import android.Manifest;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

import me.radiomesh.mesh.Bytes;
import me.radiomesh.mesh.Keys;
import me.radiomesh.mesh.MeshConfig;
import me.radiomesh.mesh.MeshNode;
import me.radiomesh.mesh.Peer;
import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.PttApp;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.alerts.AlertButton;
import me.radiomesh.ptt.alerts.AlertEntry;
import me.radiomesh.ptt.alerts.AlertMessage;
import me.radiomesh.ptt.audio.AudioEngine;
import me.radiomesh.ptt.audio.Recordings;
import me.radiomesh.ptt.bluetooth.BluetoothPttController;
import me.radiomesh.ptt.config.MeshSettings;
import me.radiomesh.ptt.config.ServerStore;
import me.radiomesh.ptt.config.TalkgroupEntry;
import me.radiomesh.ptt.config.TalkgroupStore;
import me.radiomesh.ptt.crypto.BcCurve;
import me.radiomesh.ptt.managed.ManagedConfig;
import me.radiomesh.ptt.ui.MainActivity;

/**
 * The radio: a {@link MeshNode} in push-to-talk mode, plus what a PTT screen needs — talkgroups,
 * peers, who is talking now and who talked last, private calls, alerts and messages.
 *
 * <p>Battery: while idle the service holds no wake lock and no audio hardware. The CPU wakes for
 * incoming packets (a transmission starting, the server's keepalive ping); a short wake lock is
 * taken only while audio is actually flowing.
 */
public class PttService extends Service implements SharedPreferences.OnSharedPreferenceChangeListener,
        MeshNode.Listener {
    private static final String TAG = "PttService";
    public static final String ACTION_START = "me.radiomesh.ptt.action.START";
    public static final String ACTION_DISCONNECT = "me.radiomesh.ptt.action.DISCONNECT";
    public static final String ACTION_DISMISS_ALERT = "me.radiomesh.ptt.action.DISMISS_ALERT";
    private static final int NOTIFICATION_ID = 1;
    private static final int ALERT_NOTIFICATION_ID = 2;
    private static final long ALARM_MIN_INTERVAL_MS = 5000;
    private static final long MESSAGE_MIN_INTERVAL_MS = 1000;
    private static final int HISTORY_MAX = 100;
    /** Wake lock held after audio stops, to catch the next transmission in a conversation. */
    private static final long AUDIO_TAIL_MS = 2000;

    /** UI callbacks, always on the main thread. */
    public interface Listener {
        void onRadioStateChanged();

        void onRadioMessage(String message);
    }

    /** A talkgroup as shown in the list. */
    public static final class Talkgroup {
        public final int id;
        public final String name;
        public final String path; // tag (hex): stable identity of the talkgroup
        public final int depth = 0;
        public final int members;
        public final int online;
        final Keys.Talkgroup keys;

        Talkgroup(int id, Keys.Talkgroup keys, int members, int online) {
            this.id = id;
            this.name = keys.name;
            this.path = keys.tagHex();
            this.keys = keys;
            this.members = members;
            this.online = online;
        }
    }

    public enum RadioState {OFFLINE, CONNECTING, ONLINE, RECONNECTING}

    /** A received alarm or notice, shown in the banner until dismissed. */
    public static final class Alert {
        public final String from;
        public final String talkgroup;
        public final long time;
        public final String text;
        public final AlertMessage.Level level;

        Alert(String from, String talkgroup, long time, String text, AlertMessage.Level level) {
            this.from = from;
            this.talkgroup = talkgroup;
            this.time = time;
            this.text = text;
            this.level = level;
        }
    }

    public class LocalBinder extends Binder {
        public PttService getService() {
            return PttService.this;
        }
    }

    private static final class Talker {
        final String name;
        final byte[] node;
        final boolean isPrivate;
        final String talkgroup;

        Talker(String name, byte[] node, boolean isPrivate, String talkgroup) {
            this.name = name;
            this.node = node;
            this.isPrivate = isPrivate;
            this.talkgroup = talkgroup;
        }
    }

    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final Set<Listener> mListeners = new CopyOnWriteArraySet<>();
    private final LinkedHashMap<String, Talker> mReceiving = new LinkedHashMap<>();
    private String mLastTalker;
    private String mLastTalkerTalkgroup;
    private long mLastTalkerTime;
    private boolean mSelfTalking;
    private volatile MeshNode mNode;
    private boolean mStarting;
    private String mLastError;
    private List<Keys.Talkgroup> mTalkgroups = new ArrayList<>();
    private volatile String mCurrentTag;
    /** Streams being played (touched from the mesh thread, so concurrent). */
    private final Set<String> mPlaying = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Private call partner (PTT talks to them) and when the call lapses back to the talkgroup. */
    private byte[] mPrivatePeer;
    private String mPrivateName;
    private long mPrivateUntil;
    private MeshNode.TxStream mTx;
    private Tones mTones;
    private Alarm mAlarm;
    private AudioEngine mAudio;
    private final Recordings mRecordings = new Recordings();
    private volatile String mReplaying;
    private Alert mActiveAlert;
    private long mLastAlarmSent, mLastMessageSent;
    private final LinkedList<AlertEntry> mHistory = new LinkedList<>();
    private final LinkedHashSet<String> mSeenIds = new LinkedHashSet<>();
    private int mUnread;
    private BluetoothPttController mBluetooth;
    private BroadcastReceiver mRestrictionsReceiver;
    private PowerManager.WakeLock mWakeLock;
    private WifiManager.WifiLock mWifiLock;
    private boolean mCallAudio;
    private ConnectivityManager.NetworkCallback mNetCallback;

    private final Runnable mTxTimeout = () -> {
        if (mSelfTalking) {
            Log.i(TAG, "Transmit timeout");
            stopTalking();
            if (mTones != null) mTones.denied();
            notifyMessage(getString(R.string.txTimeout));
        }
    };

    private final Runnable mReleaseAudioLocks = this::releaseAudioLocks;
    private final Runnable mPrivateExpiry = this::checkPrivateExpiry;

    private static volatile PttService sRunning;

    /** The running service, for broadcast receivers (hardware PTT keys); null when not running. */
    public static PttService running() {
        return sRunning;
    }

    // ------------------------------------------------------------------ start / stop

    /** Turns the radio on (starts the foreground service). */
    public static void start(Context context) {
        Context app = context.getApplicationContext();
        try {
            ContextCompat.startForegroundService(app, new Intent(app, PttService.class).setAction(ACTION_START));
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not start service", e);
            Toast.makeText(app, R.string.cannotStartInBackground, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_DISCONNECT.equals(action)) {
            userDisconnect();
            return START_NOT_STICKY;
        }
        if (ACTION_DISMISS_ALERT.equals(action)) {
            dismissAlert();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action) || (intent == null && Prefs.bool(this, Prefs.RADIO_ON, false))) {
            startForegroundCompat();
            startRadio();
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void startRadio() {
        if (mNode != null || mStarting) return;
        mStarting = true;
        mLastError = null;
        Prefs.get(this).edit().putBoolean(Prefs.RADIO_ON, true).apply();
        notifyChanged();
        Context app = getApplicationContext();
        // Passphrase keys are stretched (PBKDF2) the first time: keep it off the main thread.
        new Thread(() -> {
            MeshConfig cfg = MeshSettings.build(app);
            mMain.post(() -> {
                mStarting = false;
                if (!Prefs.bool(this, Prefs.RADIO_ON, false)) return; // turned off meanwhile
                if (cfg == null) {
                    mLastError = getString(R.string.errNoMeshKey);
                    stopForegroundCompat();
                    notifyChanged();
                    return;
                }
                MeshNode n = new MeshNode(BcCurve.INSTANCE, MeshSettings.loadIdentity(app), cfg);
                n.addListener(this);
                mNode = n;
                applyTalkgroups(cfg);
                n.start();
                mBluetooth.onConnected();
                registerNetworkCallback();
                PowerManager pm = getSystemService(PowerManager.class);
                applyInteractive(pm == null || pm.isInteractive());
                Log.i(TAG, "Radio on as " + n.identity().shortId() + " on network " + cfg.mesh.networkIdHex().substring(0, 8));
                notifyChanged();
            });
        }, "PttStart").start();
    }

    private void stopRadio() {
        MeshNode n = mNode;
        mNode = null;
        if (n != null) {
            n.removeListener(this);
            n.stop();
        }
        stopTalking();
        mAudio.release();
        mRecordings.clear(); // decrypted audio doesn't outlive the radio session
        mReplaying = null;
        mReceiving.clear();
        mPlaying.clear();
        mPrivatePeer = null;
        unregisterNetworkCallback();
        applyInteractive(false);
        mBluetooth.onDisconnected();
        releaseAudioLocks();
    }

    /** Applies settings changes (talkgroups, servers, name) to a running radio. */
    public void reloadConfig() {
        if (mNode == null) return;
        Context app = getApplicationContext();
        new Thread(() -> {
            MeshConfig cfg = MeshSettings.build(app);
            mMain.post(() -> {
                MeshNode n = mNode;
                if (n == null || cfg == null) return;
                if (!Arrays.equals(cfg.mesh.key, n.config().mesh.key)) {
                    // A new mesh key is a different mesh: start over.
                    stopRadio();
                    startRadio();
                    return;
                }
                n.reconfigure(cfg);
                applyTalkgroups(cfg);
                notifyChanged();
            });
        }, "PttReload").start();
    }

    private void applyTalkgroups(MeshConfig cfg) {
        mTalkgroups = new ArrayList<>(cfg.talkgroups);
        String saved = Prefs.string(this, Prefs.CURRENT_TALKGROUP, null);
        Keys.Talkgroup cur = byTag(saved);
        if (cur == null) {
            // Default: the policy's default talkgroup, else the first one.
            for (TalkgroupEntry e : TalkgroupStore.all(this)) {
                if (e.isDefault) {
                    try {
                        cur = byTag(e.keys().tagHex());
                    } catch (RuntimeException ignored) {
                    }
                    break;
                }
            }
            if (cur == null && !mTalkgroups.isEmpty()) cur = mTalkgroups.get(0);
        }
        mCurrentTag = cur == null ? null : cur.tagHex();
        updateListening();
    }

    private Keys.Talkgroup byTag(String hex) {
        if (hex == null) return null;
        for (Keys.Talkgroup t : mTalkgroups) if (t.tagHex().equals(hex)) return t;
        return null;
    }

    /** Server sends voice only for the talkgroup we're on (or all of them in scan mode). */
    private void updateListening() {
        MeshNode n = mNode;
        if (n == null) return;
        if (Prefs.bool(this, Prefs.SCAN_ALL, false)) {
            n.setListening(mTalkgroups);
        } else {
            List<Keys.Talkgroup> l = new ArrayList<>();
            Keys.Talkgroup cur = byTag(mCurrentTag);
            if (cur != null) l.add(cur);
            n.setListening(l);
        }
    }

    public void reconnectNow() {
        MeshNode n = mNode;
        if (n != null) n.onNetworkChanged();
        else start(this);
    }

    public void userDisconnect() {
        Prefs.get(this).edit().putBoolean(Prefs.RADIO_ON, false).apply();
        mMain.removeCallbacks(mTxTimeout);
        stopRadio();
        stopForegroundCompat();
        notifyChanged();
        stopSelf();
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = this;
        Prefs.get(this).registerOnSharedPreferenceChangeListener(this);
        mTones = new Tones(this);
        mAlarm = new Alarm(this);
        mAudio = new AudioEngine(msg -> notifyMessage(getString(R.string.audioError, msg)));
        mAudio.setOutputVolume(Prefs.integer(this, Prefs.OUTPUT_VOLUME, 100));
        mBluetooth = new BluetoothPttController(this, mBluetoothHost);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeshPTT:audio");
        mWakeLock.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            mWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MeshPTT:audio");
            mWifiLock.setReferenceCounted(false);
        }
        mRestrictionsReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                ManagedConfig.syncSettings(context);
                reloadConfig();
            }
        };
        ContextCompat.registerReceiver(this, mRestrictionsReceiver,
                new IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED), ContextCompat.RECEIVER_EXPORTED);
        if (wm != null) {
            mMulticastLock = wm.createMulticastLock("MeshPTT:discovery");
            mMulticastLock.setReferenceCounted(false);
        }
        IntentFilter screen = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screen.addAction(Intent.ACTION_SCREEN_OFF);
        ContextCompat.registerReceiver(this, mScreenReceiver, screen, ContextCompat.RECEIVER_EXPORTED);
    }

    private final BroadcastReceiver mScreenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyInteractive(Intent.ACTION_SCREEN_ON.equals(intent.getAction()));
        }
    };

    private WifiManager.MulticastLock mMulticastLock;

    /**
     * Screen on: some phones drop broadcast packets (LAN discovery) unless a multicast lock is
     * held, and an isolated radio looks for LAN phones every 30 s. Screen off: neither, to save
     * battery (LAN links stay up; discovery falls back to every 5 minutes).
     */
    private void applyInteractive(boolean on) {
        MeshNode n = mNode;
        if (mMulticastLock != null) {
            try {
                if (on && n != null && !mMulticastLock.isHeld()) mMulticastLock.acquire();
                else if ((!on || n == null) && mMulticastLock.isHeld()) mMulticastLock.release();
            } catch (RuntimeException ignored) {
            }
        }
        if (n != null) {
            n.setInteractive(on);
            if (on) n.onWake();
        }
    }

    @Override
    public void onDestroy() {
        if (sRunning == this) sRunning = null;
        mMain.removeCallbacksAndMessages(null);
        try {
            unregisterReceiver(mRestrictionsReceiver);
            unregisterReceiver(mScreenReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        Prefs.get(this).unregisterOnSharedPreferenceChangeListener(this);
        stopRadio();
        mBluetooth.release();
        mTones.release();
        mAlarm.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new LocalBinder();
    }

    public void addListener(Listener l) {
        mListeners.add(l);
    }

    public void removeListener(Listener l) {
        mListeners.remove(l);
    }

    private void notifyChanged() {
        mMain.post(() -> {
            updateNotification();
            for (Listener l : mListeners) l.onRadioStateChanged();
        });
    }

    private void notifyMessage(String msg) {
        mMain.post(() -> {
            if (mListeners.isEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
            for (Listener l : mListeners) l.onRadioMessage(msg);
        });
    }

    // ------------------------------------------------------------------ network changes

    private void registerNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null || mNetCallback != null) return;
        mNetCallback = new ConnectivityManager.NetworkCallback() {
            private Network mCurrent;

            @Override
            public void onAvailable(Network network) {
                if (network.equals(mCurrent)) return;
                mCurrent = network;
                MeshNode n = mNode;
                if (n != null) n.onNetworkChanged();
            }

            @Override
            public void onLost(Network network) {
                if (network.equals(mCurrent)) mCurrent = null;
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
            }
        };
        try {
            cm.registerDefaultNetworkCallback(mNetCallback);
        } catch (RuntimeException e) {
            mNetCallback = null;
        }
    }

    private void unregisterNetworkCallback() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm != null && mNetCallback != null) {
            try {
                cm.unregisterNetworkCallback(mNetCallback);
            } catch (RuntimeException ignored) {
            }
        }
        mNetCallback = null;
    }

    // ------------------------------------------------------------------ wake locks (only while audio flows)

    private void holdAudioLocks() {
        mMain.removeCallbacks(mReleaseAudioLocks);
        if (!mWakeLock.isHeld()) mWakeLock.acquire(10 * 60 * 1000L); // safety timeout
        if (mWifiLock != null && !mWifiLock.isHeld()) mWifiLock.acquire();
    }

    private void maybeReleaseAudioLocks() {
        if (mSelfTalking || !mReceiving.isEmpty() || mReplaying != null) return;
        mMain.removeCallbacks(mReleaseAudioLocks);
        mMain.postDelayed(mReleaseAudioLocks, AUDIO_TAIL_MS);
    }

    private void releaseAudioLocks() {
        if (mSelfTalking || !mReceiving.isEmpty() || mReplaying != null) return;
        if (mWakeLock != null && mWakeLock.isHeld()) mWakeLock.release();
        if (mWifiLock != null && mWifiLock.isHeld()) mWifiLock.release();
    }

    // ------------------------------------------------------------------ state for the UI

    /**
     * The radio works whenever it's on: with no server reachable it still talks to phones on the
     * local network, fixed peers and relays. The server's state is shown separately
     * ({@link #getServerStatus()}).
     */
    public RadioState getRadioState() {
        MeshNode n = mNode;
        if (n == null) return mStarting ? RadioState.CONNECTING : RadioState.OFFLINE;
        return RadioState.ONLINE;
    }

    /** Null when fine (or no servers configured), else e.g. "Server unreachable: … (retrying)". */
    public String getServerStatus() {
        MeshNode n = mNode;
        if (n == null || n.config().servers.isEmpty()) return null;
        switch (n.serverState()) {
            case ONLINE:
                return null;
            case CONNECTING:
                return getString(R.string.serverConnecting);
            default:
                String err = n.serverError();
                return TextUtils.isEmpty(err) ? getString(R.string.serverUnreachable)
                        : getString(R.string.serverUnreachableWhy, err);
        }
    }

    /** Where we're connected, for the title bar. */
    public String getConnectionLabel() {
        MeshNode n = mNode;
        if (n == null) return null;
        String server = n.serverState() == MeshNode.ServerState.ONLINE ? n.serverName() : null;
        int links = n.linkCount();
        if (server != null && links > 0) return getString(R.string.viaServerAndLinks, server, links);
        if (server != null) return server;
        if (links > 0) return getResources().getQuantityString(R.plurals.viaLinks, links, links);
        return getString(R.string.meshLanOnly);
    }

    public String getLastError() {
        MeshNode n = mNode;
        if (n != null && n.serverError() != null) return n.serverError();
        return mLastError;
    }

    public String getNetworkId() {
        MeshNode n = mNode;
        return n == null ? null : n.config().mesh.networkIdHex();
    }

    public String getNodeId() {
        MeshNode n = mNode;
        return n == null ? null : Bytes.hex(n.identity().nodeId);
    }

    public String describeLinks() {
        MeshNode n = mNode;
        return n == null ? getString(R.string.stateOffline) : n.describeLinks();
    }

    public boolean isSelfTalking() {
        return mSelfTalking;
    }

    public boolean isVoiceCallAudio() {
        return mCallAudio;
    }

    /** Name of who is talking now (most recent if several), or null. */
    public String getCurrentTalker() {
        Talker last = null;
        for (Talker t : mReceiving.values()) last = t;
        if (last == null) return null;
        return last.isPrivate ? getString(R.string.privateFrom, last.name) : last.name;
    }

    public int getReceivingCount() {
        return mReceiving.size();
    }

    public String getLastTalker() {
        return mLastTalker;
    }

    public String getLastTalkerTalkgroup() {
        return mLastTalkerTalkgroup;
    }

    public long getLastTalkerTime() {
        return mLastTalkerTime;
    }

    public Talkgroup getCurrentTalkgroup() {
        Keys.Talkgroup t = byTag(mCurrentTag);
        if (t == null) return null;
        return toTalkgroup(mTalkgroups.indexOf(t), t, peers());
    }

    private Talkgroup toTalkgroup(int idx, Keys.Talkgroup t, List<Peer> peers) {
        int members = 0, online = 0;
        for (Peer p : peers) {
            if (!p.inTalkgroup(t.tag)) continue;
            members++;
            if (p.isOnline()) online++;
        }
        return new Talkgroup(idx, t, members, online);
    }

    public List<Talkgroup> getTalkgroups() {
        List<Talkgroup> out = new ArrayList<>();
        if (mNode == null) return out;
        List<Peer> peers = peers();
        for (int i = 0; i < mTalkgroups.size(); i++) out.add(toTalkgroup(i, mTalkgroups.get(i), peers));
        return out;
    }

    private List<Peer> peers() {
        MeshNode n = mNode;
        return n == null ? new ArrayList<>() : n.peers();
    }

    /** Peers in a talkgroup (online first), or every peer when tg is null. */
    public List<Peer> getPeers(Talkgroup tg) {
        List<Peer> out = new ArrayList<>();
        for (Peer p : peers()) if (tg == null || p.inTalkgroup(tg.keys.tag)) out.add(p);
        out.sort((a, b) -> a.isOnline() != b.isOnline() ? (a.isOnline() ? -1 : 1)
                : a.displayName().compareToIgnoreCase(b.displayName()));
        return out;
    }

    // ------------------------------------------------------------------ actions

    public void selectTalkgroup(Talkgroup tg) {
        if (tg == null) return;
        mCurrentTag = tg.path;
        Prefs.get(this).edit().putString(Prefs.CURRENT_TALKGROUP, tg.path).apply();
        endPrivateCall();
        updateListening();
        notifyChanged();
    }

    /** PTT now talks privately to this phone (until {@link #endPrivateCall} or it lapses). */
    public void startPrivateCall(Peer p) {
        mPrivatePeer = p.nodeId;
        mPrivateName = p.displayName();
        touchPrivate();
        notifyChanged();
    }

    public void endPrivateCall() {
        if (mPrivatePeer == null) return;
        mPrivatePeer = null;
        mPrivateName = null;
        mMain.removeCallbacks(mPrivateExpiry);
        notifyChanged();
    }

    /** Name of the private call partner, or null when PTT goes to the talkgroup. */
    public String getPrivateCallName() {
        return mPrivatePeer == null ? null : mPrivateName;
    }

    private void touchPrivate() {
        long hang = Math.max(5, Prefs.integer(this, Prefs.PRIVATE_HANG, 30)) * 1000L;
        mPrivateUntil = System.currentTimeMillis() + hang;
        mMain.removeCallbacks(mPrivateExpiry);
        mMain.postDelayed(mPrivateExpiry, hang + 100);
        MeshNode n = mNode;
        if (n != null) n.privateCallTick();
    }

    private void checkPrivateExpiry() {
        if (mPrivatePeer == null) return;
        if (mSelfTalking || System.currentTimeMillis() < mPrivateUntil) {
            mMain.postDelayed(mPrivateExpiry, 1000);
            MeshNode n = mNode;
            if (n != null) n.privateCallTick();
            return;
        }
        for (Talker t : mReceiving.values()) {
            if (t.isPrivate) {
                mMain.postDelayed(mPrivateExpiry, 1000);
                return;
            }
        }
        endPrivateCall();
    }

    // ------------------------------------------------------------------ PTT

    private boolean mHardKeyDown;
    private long mHardKeyAt;

    /** A hardware PTT key; repeats within 400 ms count once (key event + broadcast for one press). */
    public void hardKey(boolean down) {
        long now = android.os.SystemClock.uptimeMillis();
        if (down == mHardKeyDown && now - mHardKeyAt < 400) return;
        mHardKeyDown = down;
        mHardKeyAt = now;
        if (down) pttDown();
        else pttUp();
    }

    private boolean canTalk() {
        return mNode != null && (byTag(mCurrentTag) != null || mPrivatePeer != null);
    }

    public void pttDown() {
        if (!canTalk()) {
            mTones.denied();
            return;
        }
        if (Prefs.bool(this, Prefs.PTT_TOGGLE, false)) {
            if (mSelfTalking) stopTalking();
            else startTalking();
        } else if (!mSelfTalking) {
            startTalking();
        }
    }

    public void pttUp() {
        if (!Prefs.bool(this, Prefs.PTT_TOGGLE, false) && mSelfTalking) stopTalking();
    }

    public void pttToggle() {
        if (mSelfTalking) stopTalking();
        else if (canTalk()) startTalking();
        else mTones.denied();
    }

    private void startTalking() {
        MeshNode n = mNode;
        if (n == null) return;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            mTones.denied();
            notifyMessage(getString(R.string.needMic));
            return;
        }
        MeshNode.Target target;
        if (mPrivatePeer != null) {
            target = MeshNode.Target.peer(mPrivatePeer);
            touchPrivate();
        } else {
            Keys.Talkgroup tg = byTag(mCurrentTag);
            if (tg == null) return;
            target = MeshNode.Target.talkgroup(tg);
        }
        holdAudioLocks();
        mTx = n.startTalk(target, 1, 16000, 20);
        mSelfTalking = true;
        mAudio.setMuted(Prefs.bool(this, Prefs.HALF_DUPLEX, false));
        mAudio.startCapture(mTx, Prefs.integer(this, Prefs.INPUT_BITRATE, 16000),
                Integer.parseInt(Prefs.string(this, Prefs.FRAMES_PER_PACKET, "2")),
                Prefs.integer(this, Prefs.INPUT_VOLUME, 100), Prefs.bool(this, Prefs.PREPROCESSOR, true));
        mBluetooth.onTalkState(0, true);
        if (Prefs.bool(this, Prefs.TX_TONES, true)) mTones.talkPermit();
        int timeout = Prefs.integer(this, Prefs.TX_TIMEOUT, 0);
        mMain.removeCallbacks(mTxTimeout);
        if (timeout > 0) mMain.postDelayed(mTxTimeout, timeout * 1000L);
        notifyChanged();
        // Tell the user if nobody can decrypt (no one else in the talkgroup known yet).
        MeshNode.TxStream tx = mTx;
        mMain.postDelayed(() -> {
            if (mTx == tx && mSelfTalking && tx.recipients == 0) notifyMessage(getString(R.string.noListeners));
        }, 300);
    }

    private void stopTalking() {
        if (!mSelfTalking) return;
        mSelfTalking = false;
        mMain.removeCallbacks(mTxTimeout);
        mAudio.stopCapture(); // ends the stream
        mAudio.setMuted(false);
        mTx = null;
        mBluetooth.onTalkState(0, false);
        if (Prefs.bool(this, Prefs.TX_TONES, true)) mTones.txEnd();
        if (mPrivatePeer != null) touchPrivate();
        maybeReleaseAudioLocks();
        notifyChanged();
    }

    // ------------------------------------------------------------------ mesh callbacks (mesh thread)

    @Override
    public void onStateChanged() {
        notifyChanged();
    }

    @Override
    public void onPeersChanged() {
        notifyChanged();
    }

    @Override
    public void onIdentityChanged() {
        MeshNode n = mNode;
        if (n != null) MeshSettings.saveIdentity(this, n.identity());
    }

    @Override
    public void onServersLearned(List<String> urls) {
        ServerStore.addLearned(this, urls);
    }

    @Override
    public void log(String msg) {
        Log.i("Mesh", msg);
    }

    @Override
    public void onRxStart(MeshNode.RxStream s) {
        // Decided here on the mesh thread, so no audio packet arrives before the stream is known.
        boolean hear = s.isPrivate() || Prefs.bool(this, Prefs.SCAN_ALL, false)
                || (s.talkgroup != null && s.talkgroup.tagHex().equals(mCurrentTag));
        if (!hear) return;
        mPlaying.add(s.id);
        mAudio.onRxStart(s);
        mRecordings.start(s.id, s.fromName, s.talkgroup != null ? s.talkgroup.name : null);
        mMain.post(() -> {
            holdAudioLocks();
            boolean wasIdle = mReceiving.isEmpty();
            mReceiving.put(s.id, new Talker(s.fromName, s.from, s.isPrivate(),
                    s.talkgroup != null ? s.talkgroup.name : null));
            mBluetooth.onTalkState(s.id.hashCode(), true);
            if (s.isPrivate()) {
                // Reply goes back to the caller (like a radio's private call), until it lapses.
                if (mPrivatePeer == null || !Arrays.equals(mPrivatePeer, s.from)) {
                    mPrivatePeer = s.from;
                    mPrivateName = s.fromName;
                }
                touchPrivate();
            }
            if (wasIdle && Prefs.bool(this, Prefs.RX_TONES, true)) mTones.rxStart();
            notifyChanged();
        });
    }

    @Override
    public void onRxAudio(MeshNode.RxStream s, int seq, byte[] payload) {
        if (mPlaying.contains(s.id)) {
            mAudio.onRxAudio(s, payload);
            mRecordings.add(s.id, payload);
        }
    }

    @Override
    public void onRxEnd(MeshNode.RxStream s) {
        if (!mPlaying.remove(s.id)) return;
        mAudio.onRxEnd(s);
        mRecordings.end(s.id);
        mMain.post(() -> {
            Talker t = mReceiving.remove(s.id);
            if (t == null) return;
            mBluetooth.onTalkState(s.id.hashCode(), false);
            mLastTalker = t.isPrivate ? getString(R.string.privateFrom, t.name) : t.name;
            mLastTalkerTime = System.currentTimeMillis();
            mLastTalkerTalkgroup = t.talkgroup;
            if (t.isPrivate) touchPrivate();
            if (mReceiving.isEmpty() && Prefs.bool(this, Prefs.RX_TONES, true)) mTones.rxEnd();
            maybeReleaseAudioLocks();
            notifyChanged();
        });
    }

    @Override
    public void onMessage(MeshNode.Message m) {
        mMain.post(() -> onMessageReceived(m));
    }

    // ------------------------------------------------------------------ alerts & messages

    // ------------------------------------------------------------------ replay

    /** The last {@value Recordings#MAX} received transmissions, newest first. */
    public List<Recordings.Recording> getRecordings() {
        return mRecordings.list();
    }

    /** Id of the recording being replayed, or null. */
    public String getReplaying() {
        return mReplaying;
    }

    public void replay(Recordings.Recording r) {
        holdAudioLocks();
        mReplaying = r.id;
        mAudio.playRecording(mRecordings, r, () -> mMain.post(() -> {
            if (r.id.equals(mReplaying)) mReplaying = null;
            maybeReleaseAudioLocks();
            notifyChanged();
        }));
        notifyChanged();
    }

    public void stopReplay() {
        mAudio.stopReplay();
    }

    public enum AlertResult {SENT, OFFLINE, TOO_SOON, NO_TARGET, EMPTY, FAILED, NO_RECIPIENTS}

    public AlertResult sendAlert() {
        return sendAlert(getString(R.string.alertDefEmergencyText), AlertMessage.Level.ALARM, AlertButton.TARGET_CURRENT);
    }

    /**
     * @param target {@link AlertButton#TARGET_CURRENT}, {@link AlertButton#TARGET_ALL} (every
     *               talkgroup) or a talkgroup name
     */
    public AlertResult sendAlert(String text, AlertMessage.Level level, String target) {
        if (text == null || text.trim().isEmpty()) return AlertResult.EMPTY;
        MeshNode n = mNode;
        if (n == null) return AlertResult.OFFLINE;
        List<Keys.Talkgroup> targets = new ArrayList<>();
        String where;
        if (AlertButton.TARGET_ALL.equalsIgnoreCase(target)) {
            targets.addAll(mTalkgroups);
            where = getString(R.string.alertTargetAll);
        } else if (target != null && !target.trim().isEmpty()) {
            for (Keys.Talkgroup t : mTalkgroups) if (t.name.equalsIgnoreCase(target.trim())) targets.add(t);
            if (targets.isEmpty()) return AlertResult.NO_TARGET;
            where = targets.get(0).name;
        } else {
            Keys.Talkgroup cur = byTag(mCurrentTag);
            if (cur == null) return AlertResult.NO_TARGET;
            targets.add(cur);
            where = cur.name;
        }
        if (targets.isEmpty()) return AlertResult.NO_TARGET;
        long now = System.currentTimeMillis();
        if (now - mLastMessageSent < MESSAGE_MIN_INTERVAL_MS
                || (level == AlertMessage.Level.ALARM && now - mLastAlarmSent < ALARM_MIN_INTERVAL_MS)) {
            return AlertResult.TOO_SOON;
        }
        String id = AlertMessage.newId();
        byte[] payload = AlertMessage.encode(level, text, id);
        int recipients = 0;
        for (Keys.Talkgroup t : targets) recipients += n.sendMessage(MeshNode.Target.talkgroup(t), payload);
        mLastMessageSent = now;
        if (level == AlertMessage.Level.ALARM) mLastAlarmSent = now;
        rememberId(id);
        addHistory(new AlertEntry(level, text.trim(), Prefs.username(this), where, now, true));
        if (level != AlertMessage.Level.TEXT) mAlarm.sentConfirmation();
        notifyChanged();
        return recipients == 0 ? AlertResult.NO_RECIPIENTS : AlertResult.SENT;
    }

    /** A private message; kept by the server if the phone is offline. */
    public AlertResult sendPrivateMessage(Peer p, String text, AlertMessage.Level level) {
        if (text == null || text.trim().isEmpty()) return AlertResult.EMPTY;
        MeshNode n = mNode;
        if (n == null) return AlertResult.OFFLINE;
        String id = AlertMessage.newId();
        int r = n.sendMessage(MeshNode.Target.peer(p.nodeId), AlertMessage.encode(level, text, id));
        if (r == 0) return AlertResult.NO_RECIPIENTS;
        rememberId(id);
        addHistory(new AlertEntry(level, text.trim(), Prefs.username(this), getString(R.string.privateTo, p.displayName()),
                System.currentTimeMillis(), true));
        notifyChanged();
        return AlertResult.SENT;
    }

    public Alert getActiveAlert() {
        return mActiveAlert;
    }

    public void dismissAlert() {
        mAlarm.stop();
        mActiveAlert = null;
        androidx.core.app.NotificationManagerCompat.from(this).cancel(ALERT_NOTIFICATION_ID);
        notifyChanged();
    }

    public List<AlertEntry> getHistory() {
        return new ArrayList<>(mHistory);
    }

    public int getUnreadCount() {
        return mUnread;
    }

    public void markRead() {
        if (mUnread == 0) return;
        mUnread = 0;
        notifyChanged();
    }

    private void addHistory(AlertEntry e) {
        mHistory.addFirst(e);
        while (mHistory.size() > HISTORY_MAX) mHistory.removeLast();
    }

    private boolean rememberId(String id) {
        if (id == null) return true;
        if (!mSeenIds.add(id)) return false;
        while (mSeenIds.size() > 500) {
            java.util.Iterator<String> it = mSeenIds.iterator();
            it.next();
            it.remove();
        }
        return true;
    }

    private void onMessageReceived(MeshNode.Message msg) {
        AlertMessage m = AlertMessage.decode(msg.payload, msg.fromName);
        if (!rememberId(m.id)) return;
        if (m.text.isEmpty() && m.level == AlertMessage.Level.TEXT) return;
        String where = msg.talkgroup != null ? msg.talkgroup.name : getString(R.string.privateLabel);
        long now = System.currentTimeMillis();
        String from = TextUtils.isEmpty(m.from) ? "?" : m.from;
        if (m.isQuietRadioStatus()) {
            // A radio gateway saying a transmission is queued, or went out late: a line in the history and a toast
            addHistory(new AlertEntry(AlertMessage.Level.TEXT, m.text, from, where, now, false));
            Toast.makeText(this, from + ": " + m.text, Toast.LENGTH_LONG).show();
            notifyChanged();
            return;
        }
        addHistory(new AlertEntry(m.level, m.text, from, where, now, false));
        mUnread++;
        AlertMessage.Level level = m.level;
        if (level == AlertMessage.Level.TEXT && msg.talkgroup == null) level = AlertMessage.Level.NOTICE; // private: chime
        if (level == AlertMessage.Level.TEXT) {
            notifyChanged();
            return;
        }
        if (level == AlertMessage.Level.ALARM || mActiveAlert == null || mActiveAlert.level != AlertMessage.Level.ALARM) {
            mActiveAlert = new Alert(from, where, now, m.text, level);
        }
        boolean sound = Prefs.bool(this, Prefs.ALERT_SOUND, true);
        boolean vibrate = Prefs.bool(this, Prefs.ALERT_VIBRATE, true);
        if (level == AlertMessage.Level.ALARM) {
            if (sound || vibrate) mAlarm.start(Math.max(1, Prefs.integer(this, Prefs.ALERT_DURATION, 10)), sound, vibrate);
        } else if (!mAlarm.isRunning()) {
            mAlarm.chime(sound, vibrate);
        }
        showAlertNotification(mActiveAlert);
        notifyChanged();
    }

    private void showAlertNotification(Alert a) {
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 2,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), piFlags);
        PendingIntent dismiss = PendingIntent.getService(this, 3,
                new Intent(this, PttService.class).setAction(ACTION_DISMISS_ALERT), piFlags);
        boolean alarm = a.level == AlertMessage.Level.ALARM;
        String who = a.talkgroup != null ? getString(R.string.alertNotifText, a.from, a.talkgroup) : a.from;
        String title = getString(alarm ? R.string.alertNotifTitle : R.string.noticeNotifTitle) + " · " + who;
        String body = TextUtils.isEmpty(a.text) ? who : a.text;
        Notification n = new NotificationCompat.Builder(this, PttApp.CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_alert)
                .setColor(ContextCompat.getColor(this, alarm ? R.color.tx : R.color.accent))
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setWhen(a.time)
                .setShowWhen(true)
                .setCategory(alarm ? NotificationCompat.CATEGORY_ALARM : NotificationCompat.CATEGORY_MESSAGE)
                .setPriority(alarm ? NotificationCompat.PRIORITY_MAX : NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentIntent(open)
                .setDeleteIntent(dismiss)
                .setAutoCancel(true)
                .addAction(R.drawable.ic_alert, getString(R.string.alertDismiss), dismiss)
                .build();
        try {
            androidx.core.app.NotificationManagerCompat.from(this).notify(ALERT_NOTIFICATION_ID, n);
        } catch (SecurityException ignored) {
            // notifications not allowed; the in-app banner and alarm still work
        }
    }

    // ------------------------------------------------------------------ emergency key

    private boolean mEmergencyDown;
    private long mEmergencyAt;
    private final Runnable mEmergencyFire = this::fireEmergencyKey;

    public static boolean isEmergencyKey(Context c, int keyCode) {
        int key = Prefs.integer(c, Prefs.EMERGENCY_KEY, Prefs.EMERGENCY_KEY_DEFAULT);
        return key > 0 && keyCode == key && keyCode != Prefs.integer(c, Prefs.TALK_KEY, -1)
                && Prefs.integer(c, Prefs.EMERGENCY_HOLD, Prefs.EMERGENCY_HOLD_DEFAULT) > 0;
    }

    public void emergencyKey(boolean down) {
        long now = android.os.SystemClock.uptimeMillis();
        if (down == mEmergencyDown && now - mEmergencyAt < 400) return;
        mEmergencyDown = down;
        mEmergencyAt = now;
        mMain.removeCallbacks(mEmergencyFire);
        if (!down) return;
        int hold = Prefs.integer(this, Prefs.EMERGENCY_HOLD, Prefs.EMERGENCY_HOLD_DEFAULT);
        if (hold > 0) mMain.postDelayed(mEmergencyFire, hold * 1000L);
    }

    private void fireEmergencyKey() {
        String text = Prefs.string(this, Prefs.EMERGENCY_TEXT, "");
        if (text == null || text.trim().isEmpty()) text = getString(R.string.alertDefEmergencyText);
        String target = "all".equals(Prefs.string(this, Prefs.EMERGENCY_TARGET, "current"))
                ? AlertButton.TARGET_ALL : AlertButton.TARGET_CURRENT;
        AlertResult r = sendAlert(text.trim(), AlertMessage.Level.ALARM, target);
        if (r == AlertResult.SENT) {
            Toast.makeText(this, R.string.emergencyKeySent, Toast.LENGTH_SHORT).show();
        } else {
            mTones.denied();
        }
    }

    // ------------------------------------------------------------------ preferences

    @Override
    public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if (key == null) return;
        if (BluetoothPttController.isBluetoothPref(key) && !Prefs.BLE_ADDRESS.equals(key)) {
            mBluetooth.reconfigure();
            return;
        }
        switch (key) {
            case Prefs.OUTPUT_VOLUME:
                mAudio.setOutputVolume(Prefs.integer(this, Prefs.OUTPUT_VOLUME, 100));
                break;
            case Prefs.SCAN_ALL:
                updateListening();
                break;
            case Prefs.USERNAME:
            case Prefs.MESH_KEY:
            case Prefs.LAN_DISCOVERY:
            case Prefs.RELAY:
            case Prefs.DIRECT_PRIVATE:
            case Prefs.USE_LEARNED_SERVERS:
            case Prefs.MESH_PEERS:
            case Prefs.PREKEY_RETENTION:
                reloadConfig();
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------------ Bluetooth host

    private final BluetoothPttController.Host mBluetoothHost = new BluetoothPttController.Host() {
        @Override
        public boolean isSessionConnected() {
            return mNode != null;
        }

        @Override
        public void pttDown() {
            PttService.this.pttDown();
        }

        @Override
        public void pttUp() {
            PttService.this.pttUp();
        }

        @Override
        public void pttToggle() {
            PttService.this.pttToggle();
        }

        @Override
        public boolean isBluetoothScoOn() {
            AudioManager am = getSystemService(AudioManager.class);
            if (am == null) return false;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                AudioDeviceInfo d = am.getCommunicationDevice();
                return d != null && d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO;
            }
            return am.isBluetoothScoOn();
        }

        @Override
        @SuppressWarnings("deprecation")
        public void startBluetoothSco() {
            AudioManager am = getSystemService(AudioManager.class);
            if (am == null) return;
            try {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
                        if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                            am.setCommunicationDevice(d);
                            return;
                        }
                    }
                } else {
                    am.startBluetoothSco();
                    am.setBluetoothScoOn(true);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "Bluetooth SCO", e);
            }
        }

        @Override
        @SuppressWarnings("deprecation")
        public void stopBluetoothSco() {
            AudioManager am = getSystemService(AudioManager.class);
            if (am == null) return;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    am.clearCommunicationDevice();
                } else {
                    am.setBluetoothScoOn(false);
                    am.stopBluetoothSco();
                }
                am.setMode(AudioManager.MODE_NORMAL);
            } catch (RuntimeException e) {
                Log.w(TAG, "Bluetooth SCO", e);
            }
        }

        @Override
        public void setVoiceCallAudio(boolean on) {
            mCallAudio = on;
            mAudio.setVoiceCallAudio(on);
            mTones.setStream(on ? AudioManager.STREAM_VOICE_CALL : AudioManager.STREAM_MUSIC);
            notifyChanged();
        }

        @Override
        public boolean isVoiceCallAudio() {
            return mCallAudio;
        }
    };

    // ------------------------------------------------------------------ notification

    private Notification buildNotification() {
        String title = getString(R.string.app_name);
        String text;
        switch (getRadioState()) {
            case ONLINE: {
                Talkgroup tg = getCurrentTalkgroup();
                String talker = getCurrentTalker();
                if (mSelfTalking) text = getString(R.string.notifTransmitting);
                else if (talker != null) text = getString(R.string.notifReceiving, talker);
                else if (mPrivatePeer != null) text = getString(R.string.privateWith, mPrivateName);
                else text = tg != null ? getString(R.string.notifOnTalkgroup, tg.name) : getString(R.string.stateOnline);
                String via = getConnectionLabel();
                if (via != null) title = title + " · " + via;
                String srv = getServerStatus();
                if (srv != null && !mSelfTalking && getCurrentTalker() == null) text = text + " · " + srv;
                break;
            }
            case RECONNECTING:
                text = getString(R.string.stateReconnecting);
                break;
            case CONNECTING:
                text = getString(R.string.stateConnecting);
                break;
            default:
                text = getString(R.string.stateOffline);
        }
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), piFlags);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, PttService.class).setAction(ACTION_DISCONNECT), piFlags);
        return new NotificationCompat.Builder(this, PttApp.CHANNEL_CONNECTION)
                .setSmallIcon(R.drawable.ic_stat_ptt)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .addAction(R.drawable.ic_power, getString(R.string.disconnect), stop)
                .build();
    }

    private boolean mForeground;

    private void startForegroundCompat() {
        if (mForeground) {
            updateNotification();
            return;
        }
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
            mForeground = true;
        } catch (RuntimeException e) {
            // e.g. Android 14+ refuses a microphone service while the app is in the background.
            Log.e(TAG, "startForeground failed", e);
        }
    }

    private void stopForegroundCompat() {
        if (!mForeground) return;
        mForeground = false;
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    private void updateNotification() {
        if (!mForeground) return;
        try {
            androidx.core.app.NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification());
        } catch (SecurityException ignored) {
        }
    }
}
