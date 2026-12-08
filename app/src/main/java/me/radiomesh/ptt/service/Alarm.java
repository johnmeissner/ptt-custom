/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.service;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;

/** The alarm for a received alert: a siren on the alarm stream plus vibration. */
final class Alarm {
    private static final String TAG = "Alarm";
    private final Context mContext;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private ToneGenerator mGen;
    private boolean mRunning;
    private long mUntil;

    Alarm(Context context) {
        mContext = context;
    }

    private final Runnable mBeat = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;
            if (System.currentTimeMillis() >= mUntil) {
                stop();
                return;
            }
            try {
                if (mGen != null) mGen.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 1000);
            } catch (RuntimeException e) {
                Log.w(TAG, e);
            }
            mHandler.postDelayed(this, 1000);
        }
    };

    void start(int seconds, boolean sound, boolean vibrate) {
        stop();
        mRunning = true;
        mUntil = System.currentTimeMillis() + seconds * 1000L;
        if (sound) {
            try {
                mGen = new ToneGenerator(AudioManager.STREAM_ALARM, ToneGenerator.MAX_VOLUME);
            } catch (RuntimeException e) {
                Log.w(TAG, "ToneGenerator unavailable", e);
            }
            mHandler.post(mBeat);
        } else {
            mHandler.postDelayed(this::stop, seconds * 1000L);
        }
        if (vibrate) {
            Vibrator v = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                long[] pattern = new long[Math.max(2, seconds * 2)];
                for (int i = 0; i < pattern.length; i++) pattern[i] = i % 2 == 0 ? (i == 0 ? 0 : 150) : 350;
                v.vibrate(VibrationEffect.createWaveform(pattern, -1));
            }
        }
    }

    /** A notice: one short chime (notification volume) and a short buzz. */
    void chime(boolean sound, boolean vibrate) {
        if (sound) {
            try {
                ToneGenerator g = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, ToneGenerator.MAX_VOLUME);
                g.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600);
                new Handler(Looper.getMainLooper()).postDelayed(g::release, 900);
            } catch (RuntimeException e) {
                Log.w(TAG, e);
            }
        }
        if (vibrate) {
            Vibrator v = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) {
                v.vibrate(VibrationEffect.createWaveform(new long[]{0, 200, 120, 200}, -1));
            }
        }
    }

    /** Short double beep confirming our own alert went out. */
    void sentConfirmation() {
        try {
            ToneGenerator g = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
            g.startTone(ToneGenerator.TONE_PROP_BEEP2, 200);
            new Handler(Looper.getMainLooper()).postDelayed(g::release, 400); // not cancelled by stop()
        } catch (RuntimeException e) {
            Log.w(TAG, e);
        }
    }

    boolean isRunning() {
        return mRunning;
    }

    void stop() {
        mRunning = false;
        mHandler.removeCallbacksAndMessages(null);
        if (mGen != null) {
            try {
                mGen.stopTone();
            } catch (RuntimeException ignored) {
            }
            mGen.release();
            mGen = null;
        }
        Vibrator v = (Vibrator) mContext.getSystemService(Context.VIBRATOR_SERVICE);
        if (v != null) v.cancel();
    }
}
