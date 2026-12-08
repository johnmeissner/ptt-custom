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

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Classic Bluetooth serial (SPP/RFCOMM) PTT reader for Inrico-style mics that send
 * "+PTT=P" / "+PTT=R". Connects to the first bonded device whose name matches, and keeps
 * reconnecting with backoff (so a mic without SPP costs little).
 */
@SuppressLint("MissingPermission") // checked in run()
public class SppPttClient {
    private static final String TAG = "SppPttClient";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb");
    private static final long MIN_BACKOFF_MS = 3000;
    private static final long MAX_BACKOFF_MS = 5 * 60 * 1000;

    public interface Listener {
        void onPtt(boolean down);
    }

    private final Context mContext;
    private final DeviceNameMatcher mNames;
    private final Listener mListener;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private volatile boolean mStopped;
    private volatile BluetoothSocket mSocket;
    private Thread mThread;

    public SppPttClient(Context context, String names, Listener listener) {
        mContext = context.getApplicationContext();
        mNames = new DeviceNameMatcher(names);
        mListener = listener;
    }

    public void start() {
        if (mThread != null || mNames.isEmpty()) return;
        mStopped = false;
        mThread = new Thread(this::run, "SppPtt");
        mThread.setDaemon(true);
        mThread.start();
    }

    public void stop() {
        mStopped = true;
        BluetoothSocket s = mSocket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
        if (mThread != null) {
            mThread.interrupt();
            mThread = null;
        }
    }

    private boolean canConnect() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || ContextCompat.checkSelfPermission(mContext, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private BluetoothDevice findDevice(BluetoothAdapter adapter) {
        for (BluetoothDevice d : adapter.getBondedDevices()) {
            if (mNames.matches(d.getName())) return d;
        }
        return null;
    }

    private void run() {
        long backoff = MIN_BACKOFF_MS;
        while (!mStopped) {
            BluetoothSocket socket = null;
            try {
                BluetoothManager bm = (BluetoothManager) mContext.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;
                BluetoothDevice device = (adapter != null && adapter.isEnabled() && canConnect())
                        ? findDevice(adapter) : null;
                if (device != null) {
                    adapter.cancelDiscovery();
                    socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                    mSocket = socket;
                    socket.connect();
                    Log.i(TAG, "SPP connected to " + device.getName());
                    backoff = MIN_BACKOFF_MS;
                    readLoop(socket.getInputStream());
                }
            } catch (IOException | SecurityException e) {
                Log.d(TAG, "SPP: " + e.getMessage());
            } finally {
                mSocket = null;
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            post(false); // never leave PTT stuck down after a drop
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
        }
    }

    private void readLoop(InputStream in) throws IOException {
        byte[] buf = new byte[256];
        StringBuilder pending = new StringBuilder();
        while (!mStopped) {
            int n = in.read(buf);
            if (n < 0) return;
            pending.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
            Boolean b = KnownPttProtocols.decodeAscii(pending.toString());
            if (b != null) {
                post(b);
                pending.setLength(0);
            } else if (pending.length() > 64) {
                // keep a tail in case a frame is split across reads
                pending.delete(0, pending.length() - (KnownPttProtocols.ASCII_PRESS.length() - 1));
            }
        }
    }

    private void post(boolean down) {
        mMain.post(() -> {
            if (!mStopped || !down) mListener.onPtt(down);
        });
    }
}
