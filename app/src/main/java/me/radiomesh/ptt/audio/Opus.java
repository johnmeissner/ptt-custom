/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.audio;

import android.media.MediaCodec;
import android.media.MediaFormat;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Opus via the platform's MediaCodec (software libopus in Android 10+): no native code to ship,
 * and the platform codec is well optimised. Voice is 16 kHz mono in 20 ms frames.
 */
final class Opus {
    static final int CODEC_ID = 1;
    static final int CAPTURE_RATE = 16000;
    static final int FRAME_MS = 20;
    static final int CAPTURE_FRAME = CAPTURE_RATE * FRAME_MS / 1000; // 320 samples
    /** Android's Opus decoder always outputs 48 kHz. */
    static final int PLAY_RATE = 48000;
    static final int PLAY_FRAME = PLAY_RATE * FRAME_MS / 1000; // 960 samples

    private Opus() {
    }

    static final class Encoder {
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private long pts;

        Encoder(int bitrate) throws IOException {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, CAPTURE_RATE, 1);
            f.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(6000, Math.min(64000, bitrate)));
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CAPTURE_FRAME * 2 * 4);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            try {
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
            } catch (RuntimeException e) {
                codec.release();
                throw new IOException("Opus encoder unavailable: " + e.getMessage(), e);
            }
        }

        /** Feeds one 20 ms frame; returns the Opus packets that came out (usually one). */
        List<byte[]> encode(short[] pcm, int len) {
            List<byte[]> out = new ArrayList<>();
            int in = codec.dequeueInputBuffer(20000);
            if (in >= 0) {
                ByteBuffer b = codec.getInputBuffer(in);
                if (b != null) {
                    b.clear();
                    b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, len);
                    codec.queueInputBuffer(in, 0, len * 2, pts, 0);
                    pts += FRAME_MS * 1000L;
                }
            }
            drain(out, 0);
            return out;
        }

        /** Whatever is still inside the encoder. */
        List<byte[]> flush() {
            List<byte[]> out = new ArrayList<>();
            drain(out, 5000);
            return out;
        }

        private void drain(List<byte[]> out, long timeoutUs) {
            while (true) {
                int idx = codec.dequeueOutputBuffer(info, timeoutUs);
                if (idx >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(idx);
                    if (ob != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        byte[] pkt = new byte[info.size];
                        ob.position(info.offset);
                        ob.get(pkt);
                        out.add(pkt);
                    }
                    codec.releaseOutputBuffer(idx, false);
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    return;
                }
                // INFO_OUTPUT_FORMAT_CHANGED etc.: keep going
            }
        }

        void release() {
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
            }
            codec.release();
        }
    }

    static final class Decoder {
        private final MediaCodec codec;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private long pts;

        Decoder() throws IOException {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, PLAY_RATE, 1);
            f.setByteBuffer("csd-0", opusHead());
            f.setByteBuffer("csd-1", le64(0)); // pre-skip (ns)
            f.setByteBuffer("csd-2", le64(80_000_000L)); // seek pre-roll (ns)
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
            try {
                codec.configure(f, null, null, 0);
                codec.start();
            } catch (RuntimeException e) {
                codec.release();
                throw new IOException("Opus decoder unavailable: " + e.getMessage(), e);
            }
        }

        private static ByteBuffer opusHead() {
            ByteBuffer b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
            b.put("OpusHead".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            b.put((byte) 1);           // version
            b.put((byte) 1);           // channels
            b.putShort((short) 0);     // pre-skip
            b.putInt(CAPTURE_RATE);    // original input rate (informational)
            b.putShort((short) 0);     // output gain
            b.put((byte) 0);           // channel mapping family
            b.flip();
            return b;
        }

        private static ByteBuffer le64(long v) {
            ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            b.putLong(v);
            b.flip();
            return b;
        }

        /** Decodes one packet to 48 kHz PCM (empty if the codec produced nothing yet). */
        short[] decode(byte[] packet) {
            int in = codec.dequeueInputBuffer(10000);
            if (in >= 0) {
                ByteBuffer b = codec.getInputBuffer(in);
                if (b != null) {
                    b.clear();
                    b.put(packet);
                    codec.queueInputBuffer(in, 0, packet.length, pts, 0);
                    pts += FRAME_MS * 1000L;
                }
            }
            short[] out = new short[0];
            for (int tries = 0; tries < 4; tries++) {
                int idx = codec.dequeueOutputBuffer(info, 3000);
                if (idx >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(idx);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        short[] pcm = new short[info.size / 2];
                        ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm);
                        short[] joined = new short[out.length + pcm.length];
                        System.arraycopy(out, 0, joined, 0, out.length);
                        System.arraycopy(pcm, 0, joined, out.length, pcm.length);
                        out = joined;
                    }
                    codec.releaseOutputBuffer(idx, false);
                    if (out.length >= PLAY_FRAME) break;
                } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (out.length > 0) break;
                }
            }
            return out;
        }

        void release() {
            try {
                codec.stop();
            } catch (RuntimeException ignored) {
            }
            codec.release();
        }
    }

    // ------------------------------------------------------------------ packet framing

    /** Several 20 ms Opus frames in one mesh packet: n(1) then n x [len(2) data]. */
    static byte[] pack(List<byte[]> frames) {
        int size = 1;
        for (byte[] f : frames) size += 2 + f.length;
        ByteBuffer b = ByteBuffer.allocate(size);
        b.put((byte) frames.size());
        for (byte[] f : frames) {
            b.putShort((short) f.length);
            b.put(f);
        }
        return b.array();
    }

    public static List<byte[]> unpack(byte[] payload) {
        List<byte[]> out = new ArrayList<>();
        if (payload.length < 1) return out;
        ByteBuffer b = ByteBuffer.wrap(payload);
        int n = b.get() & 0xFF;
        for (int i = 0; i < n && b.remaining() >= 2; i++) {
            int len = b.getShort() & 0xFFFF;
            if (len > b.remaining()) break;
            byte[] f = new byte[len];
            b.get(f);
            out.add(f);
        }
        return out;
    }
}
