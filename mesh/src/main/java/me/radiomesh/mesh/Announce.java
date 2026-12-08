package me.radiomesh.mesh;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * "I'm here": a phone's identity key, current prekey, display name and talkgroup tags, signed
 * with its identity key and encrypted with the mesh key (so servers and outsiders learn nothing,
 * not even names). Announces flood through the mesh; servers cache the latest one per phone.
 */
public final class Announce {
    public static final int FLAG_RELAY = 0x01;

    public byte[] edPublic;
    public byte[] nodeId;
    public long timestamp;
    public long prekeyId;
    public byte[] prekeyPublic;
    public int flags;
    public String name;
    public List<byte[]> tags = new ArrayList<>();

    private static final byte[] SIG_LABEL = Bytes.utf8("PTTANN1");

    public static Frame build(Identity id, Keys.Mesh mesh, String name, List<byte[]> tags, int flags, long now) {
        Bytes.Writer p = new Bytes.Writer()
                .raw(id.edPublic).u64(now).u32(id.currentPrekeyId()).raw(id.currentPrekeyPublic())
                .u8(flags).str8(name).u8(Math.min(tags.size(), 64));
        for (int i = 0; i < Math.min(tags.size(), 64); i++) p.raw(tags.get(i));
        byte[] unsigned = p.bytes();
        byte[] sig = id.sign(Bytes.concat(SIG_LABEL, id.nodeId, unsigned));
        byte[] plain = Bytes.concat(unsigned, sig);
        byte[] nonce = Crypto.random(12);
        byte[] ct = Crypto.seal(mesh.announceKey, nonce, id.nodeId, plain);
        return new Frame(Frame.ANNOUNCE, 0, id.nodeId, Frame.BROADCAST, Bytes.concat(nonce, ct));
    }

    public static Announce parse(Frame f, Keys.Mesh mesh, Curve curve) throws MeshException {
        if (f.body.length < 12 + Crypto.GCM_TAG) throw new MeshException("short announce");
        byte[] nonce = Arrays.copyOf(f.body, 12);
        byte[] plain = Crypto.open(mesh.announceKey, nonce, f.src, Arrays.copyOfRange(f.body, 12, f.body.length));
        if (plain.length < 64) throw new MeshException("short announce");
        byte[] unsigned = Arrays.copyOf(plain, plain.length - 64);
        byte[] sig = Arrays.copyOfRange(plain, plain.length - 64, plain.length);
        Bytes.Reader r = new Bytes.Reader(unsigned);
        Announce a = new Announce();
        a.edPublic = r.raw(32);
        a.nodeId = Identity.nodeIdOf(a.edPublic);
        if (!Arrays.equals(a.nodeId, f.src)) throw new MeshException("announce node id mismatch");
        if (!curve.verify(a.edPublic, Bytes.concat(SIG_LABEL, a.nodeId, unsigned), sig)) {
            throw new MeshException("bad announce signature");
        }
        a.timestamp = r.u64();
        a.prekeyId = r.u32();
        a.prekeyPublic = r.raw(32);
        a.flags = r.u8();
        a.name = r.str8();
        int n = r.u8();
        for (int i = 0; i < n; i++) a.tags.add(r.raw(16));
        return a;
    }
}
