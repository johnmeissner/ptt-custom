/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.service;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.util.Log;

/** Radio-style tones: talk permit, end of transmission, incoming call start/end, denied. */
final class Tones {
    private static final String TAG = "Tones";
    private static final int VOLUME = 70;
    private ToneGenerator mGen;
    private int mStream;

    Tones(Context context) {
        mStream = AudioManager.STREAM_MUSIC;
        if (me.radiomesh.ptt.Prefs.bool(context, me.radiomesh.ptt.Prefs.BT_AUTO_SCO, false)) {
            mStream = AudioManager.STREAM_VOICE_CALL;
        }
    }

    void setStream(int stream) {
        if (stream == mStream) return;
        release();
        mStream = stream;
    }

    private ToneGenerator gen() {
        if (mGen == null) {
            try {
                mGen = new ToneGenerator(mStream, VOLUME);
            } catch (RuntimeException e) {
                Log.w(TAG, "ToneGenerator unavailable", e);
            }
        }
        return mGen;
    }

    private void play(int tone, int ms) {
        ToneGenerator g = gen();
        if (g != null) {
            try {
                g.startTone(tone, ms);
            } catch (RuntimeException e) {
                Log.w(TAG, e);
            }
        }
    }

    void talkPermit() {
        play(ToneGenerator.TONE_PROP_BEEP, 90);
    }

    void txEnd() {
        play(ToneGenerator.TONE_PROP_ACK, 120);
    }

    void rxStart() {
        play(ToneGenerator.TONE_PROP_BEEP2, 80);
    }

    void rxEnd() {
        play(ToneGenerator.TONE_PROP_PROMPT, 120);
    }

    void denied() {
        play(ToneGenerator.TONE_PROP_NACK, 250);
    }

    void release() {
        if (mGen != null) {
            mGen.release();
            mGen = null;
        }
    }
}
