package me.radiomesh.mesh;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * End-to-end envelope for a transmission (VOICE_KEY) or a message (MESSAGE).
 *
 * <p>The sender picks a random 256-bit content key and a fresh ephemeral X25519 key. For each
 * recipient it derives a wrapping key from ECDH(ephemeral, recipient's current prekey), salted
 * with the talkgroup key (group) or mesh key (private), and encrypts the content key with it.
 * So a recipient needs both the pre-shared key <i>and</i> its live prekey; once prekeys and the
 * ephemeral key are erased, recorded traffic can't be decrypted (forward secrecy). The whole
 * envelope is signed with the sender's identity key.
 *
 * <pre>
 * streamId(8) ts(8) senderEdPub(32) ephPub(32) chunk(1) chunks(1) n(1)
 *   n x [ recipient(8) prekeyId(4) wrappedKey(48) ]
 * payloadLen(2) payload (AES-GCM under the content key, nonce = streamId|FFFF|0000)
 * signature(64)
 * </pre>
 * Large groups are split into several envelopes ("chunks") sharing streamId and ephemeral key.
 */
public final class Seal {
    public static final int WRAP_LEN = 8 + 4 + 48;
    public static final int MAX_PER_CHUNK = 16;
    private static final byte[] SIG_LABEL = Bytes.utf8("PTTSEAL1");

    /** A recipient's id and the prekey to wrap to. */
    public static final class Recipient {
        public final byte[] nodeId;
        public final long prekeyId;
        public final byte[] prekeyPublic;

        public Recipient(byte[] nodeId, long prekeyId, byte[] prekeyPublic) {
            this.nodeId = nodeId;
            this.prekeyId = prekeyId;
            this.prekeyPublic = prekeyPublic;
        }
    }

    /** An opened envelope. */
    public static final class Opened {
        public byte[] streamId;
        public long timestamp;
        public byte[] senderEdPublic;
        public byte[] contentKey;
        public byte[] payload;
    }

    private Seal() {
    }

    static byte[] payloadNonce(byte[] streamId) {
        return Bytes.concat(streamId, new byte[]{(byte) 0xFF, (byte) 0xFF, 0, 0});
    }

    /** Nonce for voice packet seq (0..65534) of a stream. */
    static byte[] voiceNonce(byte[] streamId, int seq) {
        return Bytes.concat(streamId, new byte[]{(byte) (seq >> 8), (byte) seq, 0, 0});
    }

    private static byte[] wrapKey(byte[] shared, byte[] salt, byte[] streamId, byte[] recipient, byte[] dst) {
        return Crypto.hkdf(salt, shared, Bytes.concat(Bytes.utf8("ptt wrap v1"), streamId, recipient, dst), 32);
    }

    /**
     * Builds the envelope frames.
     *
     * @param salt talkgroup key (group) or mesh key (private)
     * @param dst  talkgroup tag or recipient node id
     */
    public static List<Frame> build(Curve curve, Identity me, int type, int flags, byte[] dst, byte[] salt,
                                    byte[] streamId, byte[] contentKey, byte[] payloadPlain,
                                    List<Recipient> recipients) throws MeshException {
        byte[] ephPriv = curve.x25519Private();
        byte[] ephPub = curve.x25519Public(ephPriv);
        byte[] payload = Crypto.seal(contentKey, payloadNonce(streamId), streamId, payloadPlain);
        long ts = System.currentTimeMillis();
        List<Frame> frames = new ArrayList<>();
        int chunks = Math.max(1, (recipients.size() + MAX_PER_CHUNK - 1) / MAX_PER_CHUNK);
        try {
            for (int c = 0; c < chunks; c++) {
                List<Recipient> part = recipients.subList(Math.min(recipients.size(), c * MAX_PER_CHUNK),
                        Math.min(recipients.size(), (c + 1) * MAX_PER_CHUNK));
                Bytes.Writer w = new Bytes.Writer().raw(streamId).u64(ts).raw(me.edPublic).raw(ephPub)
                        .u8(c).u8(chunks).u8(part.size());
                for (Recipient r : part) {
                    byte[] shared;
                    try {
                        shared = curve.x25519(ephPriv, r.prekeyPublic);
                    } catch (MeshException e) {
                        continue; // bad prekey; skip that recipient
                    }
                    byte[] wk = wrapKey(shared, salt, streamId, r.nodeId, dst);
                    w.raw(r.nodeId, 0, 8).u32(r.prekeyId).raw(Crypto.seal(wk, new byte[12], ephPub, contentKey));
                    Crypto.wipe(shared);
                    Crypto.wipe(wk);
                }
                w.u16(payload.length).raw(payload);
                Frame f = new Frame(type, flags, me.nodeId, dst, new byte[0]);
                byte[] unsigned = w.bytes();
                byte[] sig = me.sign(Bytes.concat(SIG_LABEL, f.signedHeader(), unsigned));
                frames.add(new Frame(type, 0, flags, f.packetId, me.nodeId, dst, Bytes.concat(unsigned, sig)));
            }
        } finally {
            Crypto.wipe(ephPriv);
        }
        return frames;
    }

    /**
     * Opens an envelope addressed (among others) to {@code me}.
     *
     * @return null if this chunk has no wrap for us (another chunk may)
     */
    public static Opened open(Curve curve, Identity me, Frame f, byte[] salt) throws MeshException {
        if (f.body.length < 64) throw new MeshException("short envelope");
        byte[] unsigned = Arrays.copyOf(f.body, f.body.length - 64);
        byte[] sig = Arrays.copyOfRange(f.body, f.body.length - 64, f.body.length);
        Bytes.Reader r = new Bytes.Reader(unsigned);
        Opened o = new Opened();
        o.streamId = r.raw(8);
        o.timestamp = r.u64();
        o.senderEdPublic = r.raw(32);
        if (!Arrays.equals(Identity.nodeIdOf(o.senderEdPublic), f.src)) throw new MeshException("sender mismatch");
        if (!curve.verify(o.senderEdPublic, Bytes.concat(SIG_LABEL, f.signedHeader(), unsigned), sig)) {
            throw new MeshException("bad envelope signature");
        }
        byte[] ephPub = r.raw(32);
        r.u8(); // chunk
        r.u8(); // chunks
        int n = r.u8();
        byte[] wrapped = null;
        long prekeyId = -1;
        for (int i = 0; i < n; i++) {
            byte[] rid = r.raw(8);
            long pid = r.u32();
            byte[] w = r.raw(48);
            if (Bytes.prefixEquals(rid, me.nodeId, 8)) {
                wrapped = w;
                prekeyId = pid;
            }
        }
        byte[] payload = r.raw(r.u16());
        if (wrapped == null) return null;
        byte[] pk = me.prekeyPrivate(prekeyId);
        if (pk == null) throw new MeshException("prekey " + prekeyId + " expired or unknown");
        byte[] shared = curve.x25519(pk, ephPub);
        Crypto.wipe(pk);
        byte[] wk = wrapKey(shared, salt, o.streamId, me.nodeId, f.dst);
        Crypto.wipe(shared);
        o.contentKey = Crypto.open(wk, new byte[12], ephPub, wrapped);
        Crypto.wipe(wk);
        o.payload = Crypto.open(o.contentKey, payloadNonce(o.streamId), o.streamId, payload);
        return o;
    }

    /** The stream id of an envelope without opening it (to match chunks and voice packets). */
    static byte[] streamIdOf(Frame f) {
        return f.body.length >= 8 ? Arrays.copyOf(f.body, 8) : null;
    }
}
