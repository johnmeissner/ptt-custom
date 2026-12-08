package me.radiomesh.mesh;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * This phone's long-term identity (Ed25519) and its rotating X25519 prekeys.
 *
 * <p>Every transmission's key is wrapped to the recipients' current prekeys with a fresh
 * ephemeral key. A prekey is replaced every hour and its private half is erased once
 * {@link #retentionMs} has passed, after which nothing recorded earlier can be decrypted, even
 * with every long-term key in hand (forward secrecy).
 */
public final class Identity {
    public static final long ROTATE_MS = 60 * 60 * 1000L;

    public final byte[] edPrivate;
    public final byte[] edPublic;
    public final byte[] nodeId;
    /** prekey id (hours since epoch) -> private key, oldest first. */
    private final TreeMap<Long, byte[]> prekeys = new TreeMap<>();
    private final Curve curve;
    private long retentionMs = 24 * ROTATE_MS;

    private Identity(Curve curve, byte[] edPrivate) {
        this.curve = curve;
        this.edPrivate = edPrivate;
        this.edPublic = curve.ed25519Public(edPrivate);
        this.nodeId = nodeIdOf(edPublic);
    }

    public static Identity create(Curve curve) {
        Identity id = new Identity(curve, curve.ed25519Private());
        id.rotateIfNeeded(System.currentTimeMillis());
        return id;
    }

    public static byte[] nodeIdOf(byte[] edPublic) {
        byte[] h = Crypto.sha256(edPublic);
        byte[] id = new byte[16];
        System.arraycopy(h, 0, id, 0, 16);
        return id;
    }

    public void setRetentionMs(long ms) {
        retentionMs = Math.max(ROTATE_MS, ms);
    }

    /** Makes a new prekey at the top of each hour and erases expired ones. @return true if changed */
    public synchronized boolean rotateIfNeeded(long now) {
        long current = now / ROTATE_MS;
        boolean changed = false;
        if (!prekeys.containsKey(current)) {
            prekeys.put(current, curve.x25519Private());
            changed = true;
        }
        long oldest = (now - retentionMs) / ROTATE_MS;
        while (!prekeys.isEmpty() && prekeys.firstKey() < oldest) {
            Crypto.wipe(prekeys.pollFirstEntry().getValue());
            changed = true;
        }
        return changed;
    }

    public synchronized long currentPrekeyId() {
        return prekeys.lastKey();
    }

    public synchronized byte[] currentPrekeyPublic() {
        return curve.x25519Public(prekeys.lastEntry().getValue());
    }

    public synchronized byte[] prekeyPrivate(long id) {
        byte[] k = prekeys.get(id);
        return k == null ? null : k.clone();
    }

    public byte[] sign(byte[] message) {
        return curve.sign(edPrivate, message);
    }

    public String shortId() {
        return Bytes.hex(nodeId, 0, 4);
    }

    // ------------------------------------------------------------------ storage

    public synchronized byte[] serialize() {
        Bytes.Writer w = new Bytes.Writer().u8(1).raw(edPrivate).u16(prekeys.size());
        for (Map.Entry<Long, byte[]> e : prekeys.entrySet()) w.u64(e.getKey()).raw(e.getValue());
        return w.bytes();
    }

    public static Identity deserialize(Curve curve, byte[] data) throws MeshException {
        Bytes.Reader r = new Bytes.Reader(data);
        if (r.u8() != 1) throw new MeshException("unknown identity format");
        Identity id = new Identity(curve, r.raw(32));
        int n = r.u16();
        for (int i = 0; i < n; i++) id.prekeys.put(r.u64(), r.raw(32));
        id.rotateIfNeeded(System.currentTimeMillis());
        return id;
    }

    synchronized List<Long> prekeyIds() {
        return new ArrayList<>(prekeys.keySet());
    }
}
