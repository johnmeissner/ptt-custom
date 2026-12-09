/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.audio;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.NoiseSuppressor;
import android.os.Process;
import android.util.Log;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import me.radiomesh.mesh.MeshNode;

/**
 * Microphone -> Opus -> mesh, and mesh -> Opus -> speaker (mixing several talkers).
 *
 * <p>Battery: the microphone is open only while transmitting, and the speaker output only while
 * someone is talking (plus a short tail); between transmissions no audio hardware is held and no
 * thread runs.
 */
public final class AudioEngine {
    private static final String TAG = "AudioEngine";
    /** Frames buffered before a stream starts playing (absorbs network jitter). */
    private static final int START_FRAMES = 3;
    /** Above this many queued frames the oldest are dropped, to keep latency low. */
    private static final int MAX_QUEUE = 15;
    private static final long IDLE_RELEASE_MS = 3000;

    public interface Listener {
        void onAudioError(String message);
    }

    private final Listener mListener;
    private volatile boolean mVoiceCall;
    private volatile boolean mMuted;
    private volatile float mOutputGain = 1f;

    public AudioEngine(Listener listener) {
        mListener = listener;
    }

    /** Route through a Bluetooth headset (voice-call audio) instead of the loudspeaker. */
    public void setVoiceCallAudio(boolean on) {
        if (mVoiceCall == on) return;
        mVoiceCall = on;
        synchronized (mLock) {
            mRebuildTrack = true;
        }
    }

    /** Half duplex: silence the speaker while transmitting. */
    public void setMuted(boolean muted) {
        mMuted = muted;
    }

    public void setOutputVolume(int percent) {
        mOutputGain = Math.max(0, Math.min(200, percent)) / 100f;
    }

    // ------------------------------------------------------------------ transmit

    private Thread mCapture;
    private volatile boolean mCapturing;

    /**
     * Starts capturing into {@code stream}. Ends the stream when capture stops.
     *
     * @param framesPerPacket 20 ms frames per mesh packet (more = fewer packets, more latency)
     */
    public synchronized void startCapture(MeshNode.TxStream stream, int bitrate, int framesPerPacket,
                                          int inputVolume, boolean noiseSuppression) {
        stopCapture();
        mCapturing = true;
        final boolean voiceCall = mVoiceCall;
        mCapture = new Thread(() -> captureLoop(stream, bitrate, Math.max(1, framesPerPacket), inputVolume / 100f,
                noiseSuppression, voiceCall), "ptt-capture");
        mCapture.start();
    }

    public synchronized void stopCapture() {
        mCapturing = false;
        Thread t = mCapture;
        mCapture = null;
        if (t != null) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @SuppressLint("MissingPermission") // checked by the service before talking
    private void captureLoop(MeshNode.TxStream stream, int bitrate, int fpp, float gain, boolean ns, boolean voiceCall) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord rec = null;
        Opus.Encoder enc = null;
        NoiseSuppressor suppressor = null;
        try {
            int min = AudioRecord.getMinBufferSize(Opus.CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            rec = new AudioRecord(voiceCall ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.MIC,
                    Opus.CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(min, Opus.CAPTURE_FRAME * 2 * 8));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("microphone unavailable");
            if (ns && NoiseSuppressor.isAvailable()) {
                suppressor = NoiseSuppressor.create(rec.getAudioSessionId());
                if (suppressor != null) suppressor.setEnabled(true);
            }
            enc = new Opus.Encoder(bitrate);
            rec.startRecording();
            short[] pcm = new short[Opus.CAPTURE_FRAME];
            List<byte[]> pending = new ArrayList<>();
            while (mCapturing) {
                int got = 0;
                while (got < pcm.length && mCapturing) {
                    int n = rec.read(pcm, got, pcm.length - got);
                    if (n < 0) throw new IOException("microphone read failed (" + n + ")");
                    got += n;
                }
                if (got < pcm.length) break;
                if (gain != 1f) {
                    for (int i = 0; i < pcm.length; i++) {
                        int v = Math.round(pcm[i] * gain);
                        pcm[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                    }
                }
                pending.addAll(enc.encode(pcm, pcm.length));
                while (pending.size() >= fpp) {
                    stream.send(Opus.pack(new ArrayList<>(pending.subList(0, fpp))));
                    pending.subList(0, fpp).clear();
                }
            }
            pending.addAll(enc.flush());
            if (!pending.isEmpty()) stream.send(Opus.pack(pending));
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "Capture failed", e);
            mListener.onAudioError(e.getMessage());
        } finally {
            stream.end();
            if (rec != null) {
                try {
                    rec.stop();
                } catch (RuntimeException ignored) {
                }
                rec.release();
            }
            if (suppressor != null) suppressor.release();
            if (enc != null) enc.release();
        }
    }

    // ------------------------------------------------------------------ receive

    private static final class Rx {
        final ArrayDeque<byte[]> frames = new ArrayDeque<>();
        /** A replayed recording: all frames queued up front, never trimmed. */
        boolean replay;
        Runnable onDone;
        short[] leftover = new short[0];
        Opus.Decoder decoder;
        boolean playing;
        boolean ended;
        final long started = System.currentTimeMillis();
    }

    private final Object mLock = new Object();
    private final Map<String, Rx> mStreams = new LinkedHashMap<>();
    private Thread mPlayer;
    private boolean mRebuildTrack;

    public void onRxStart(MeshNode.RxStream s) {
        synchronized (mLock) {
            if (!mStreams.containsKey(s.id)) mStreams.put(s.id, new Rx());
            ensurePlayer();
            mLock.notifyAll();
        }
    }

    public void onRxAudio(MeshNode.RxStream s, byte[] payload) {
        List<byte[]> frames = Opus.unpack(payload);
        synchronized (mLock) {
            Rx rx = mStreams.get(s.id);
            if (rx == null) {
                rx = new Rx();
                mStreams.put(s.id, rx);
            }
            rx.frames.addAll(frames);
            while (!rx.replay && rx.frames.size() > MAX_QUEUE) rx.frames.pollFirst();
            ensurePlayer();
            mLock.notifyAll();
        }
    }

    public void onRxEnd(MeshNode.RxStream s) {
        synchronized (mLock) {
            Rx rx = mStreams.get(s.id);
            if (rx != null) rx.ended = true;
            mLock.notifyAll();
        }
    }

    private void ensurePlayer() {
        if (mPlayer != null && mPlayer.isAlive()) return;
        mPlayer = new Thread(this::playLoop, "ptt-playback");
        mPlayer.start();
    }

    private AudioTrack buildTrack() {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(mVoiceCall ? AudioAttributes.USAGE_VOICE_COMMUNICATION : AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();
        AudioFormat fmt = new AudioFormat.Builder().setSampleRate(Opus.PLAY_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build();
        int min = AudioTrack.getMinBufferSize(Opus.PLAY_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack t = new AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
                .setBufferSizeInBytes(Math.max(min, Opus.PLAY_FRAME * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        t.play();
        return t;
    }

    private void playLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioTrack track = null;
        short[] mix = new short[Opus.PLAY_FRAME];
        int[] acc = new int[Opus.PLAY_FRAME];
        long idleSince = 0;
        try {
            while (true) {
                List<Rx> active = new ArrayList<>();
                synchronized (mLock) {
                    // Drop finished streams; start ones with enough buffered.
                    mStreams.entrySet().removeIf(e -> {
                        Rx r = e.getValue();
                        boolean done = r.ended && r.frames.isEmpty() && r.leftover.length == 0;
                        boolean stale = !r.playing && System.currentTimeMillis() - r.started > 5000 && r.frames.isEmpty();
                        if (done || stale) {
                            if (r.decoder != null) r.decoder.release();
                            if (r.onDone != null) r.onDone.run();
                        }
                        return done || stale;
                    });
                    for (Rx r : mStreams.values()) {
                        if (!r.playing && (r.frames.size() >= START_FRAMES || r.ended
                                || (!r.frames.isEmpty() && System.currentTimeMillis() - r.started > 150))) {
                            r.playing = true;
                        }
                        if (r.playing) active.add(r);
                    }
                    if (active.isEmpty()) {
                        if (mStreams.isEmpty()) {
                            if (idleSince == 0) idleSince = System.currentTimeMillis();
                            if (System.currentTimeMillis() - idleSince > IDLE_RELEASE_MS) {
                                mPlayer = null;
                                return; // nothing to play: release the speaker and end the thread
                            }
                        }
                        try {
                            mLock.wait(track == null ? 500 : 20);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (track == null) continue;
                    } else {
                        idleSince = 0;
                    }
                    if (mRebuildTrack && track != null) {
                        track.release();
                        track = null;
                    }
                    mRebuildTrack = false;
                }
                if (track == null) track = buildTrack();
                java.util.Arrays.fill(acc, 0);
                for (Rx r : active) addFrame(r, acc);
                float g = mMuted ? 0f : mOutputGain;
                for (int i = 0; i < mix.length; i++) {
                    int v = Math.round(acc[i] * g);
                    mix[i] = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
                }
                track.write(mix, 0, mix.length); // blocks: paces the loop at real time
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Playback failed", e);
            mListener.onAudioError(e.getMessage());
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (RuntimeException ignored) {
                }
                track.release();
            }
            synchronized (mLock) {
                if (mPlayer == Thread.currentThread()) mPlayer = null;
            }
        }
    }

    /** Adds 20 ms of one stream's audio to the mix (silence on underrun). */
    private void addFrame(Rx r, int[] acc) {
        short[] pcm = r.leftover;
        while (pcm.length < Opus.PLAY_FRAME) {
            byte[] f;
            synchronized (mLock) {
                f = r.frames.pollFirst();
            }
            if (f == null) break;
            try {
                if (r.decoder == null) r.decoder = new Opus.Decoder();
                short[] d = r.decoder.decode(f);
                short[] joined = new short[pcm.length + d.length];
                System.arraycopy(pcm, 0, joined, 0, pcm.length);
                System.arraycopy(d, 0, joined, pcm.length, d.length);
                pcm = joined;
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "Decode failed", e);
                break;
            }
        }
        int n = Math.min(pcm.length, Opus.PLAY_FRAME);
        for (int i = 0; i < n; i++) acc[i] += pcm[i];
        short[] rest = new short[pcm.length - n];
        System.arraycopy(pcm, n, rest, 0, rest.length);
        r.leftover = rest;
    }

    /** Plays a recorded transmission (mixed with any live audio). {@code onDone} runs on the audio thread. */
    public void playRecording(Recordings recs, Recordings.Recording rec, Runnable onDone) {
        List<byte[]> frames = recs.frames(rec);
        synchronized (mLock) {
            Rx rx = new Rx();
            rx.replay = true;
            rx.ended = true;
            rx.onDone = onDone;
            rx.frames.addAll(frames);
            Rx old = mStreams.put("replay", rx);
            if (old != null) {
                old.frames.clear();
                if (old.onDone != null) old.onDone.run();
            }
            ensurePlayer();
            mLock.notifyAll();
        }
    }

    public void stopReplay() {
        synchronized (mLock) {
            Rx r = mStreams.get("replay");
            if (r != null) {
                r.frames.clear();
                r.leftover = new short[0];
            }
            mLock.notifyAll();
        }
    }

    public void release() {
        stopCapture();
        synchronized (mLock) {
            for (Rx r : mStreams.values()) r.ended = true;
            mStreams.clear();
            mLock.notifyAll();
        }
    }
}
