package me.radiomesh.mesh;

import java.util.Arrays;

/**
 * A mesh frame: the unit routed between phones, relays and servers.
 *
 * <pre>
 * ver(1) type(1) hops(1) flags(1) packetId(8) src(16) dst(16) body...
 * </pre>
 * dst is a node ID (unicast), a talkgroup tag (flag GROUP) or all zeros (broadcast). Only this
 * header is visible to relays and servers; bodies are encrypted.
 */
public final class Frame {
    public static final int VERSION = 1;
    public static final int HEADER = 44;

    public static final int ANNOUNCE = 0x01;
    public static final int VOICE_KEY = 0x10;
    public static final int VOICE = 0x11;
    public static final int MESSAGE = 0x20;
    public static final int PUNCH = 0x30;

    public static final int FLAG_GROUP = 0x01;
    public static final int FLAG_PRIVATE = 0x02;
    public static final int FLAG_STORE = 0x04;

    public static final int MAX_HOPS = 8;
    public static final byte[] BROADCAST = new byte[16];

    public final int type;
    public int hops;
    public final int flags;
    public final byte[] packetId;
    public final byte[] src;
    public final byte[] dst;
    public final byte[] body;

    public Frame(int type, int flags, byte[] src, byte[] dst, byte[] body) {
        this(type, 0, flags, Crypto.random(8), src, dst, body);
    }

    Frame(int type, int hops, int flags, byte[] packetId, byte[] src, byte[] dst, byte[] body) {
        this.type = type;
        this.hops = hops;
        this.flags = flags;
        this.packetId = packetId;
        this.src = src;
        this.dst = dst;
        this.body = body;
    }

    public boolean isGroup() {
        return (flags & FLAG_GROUP) != 0;
    }

    public boolean isBroadcast() {
        return Bytes.isZero(dst);
    }

    public boolean isUnicast() {
        return !isGroup() && !isBroadcast();
    }

    public byte[] encode() {
        return new Bytes.Writer().u8(VERSION).u8(type).u8(hops).u8(flags).raw(packetId).raw(src).raw(dst)
                .raw(body).bytes();
    }

    public static Frame decode(byte[] b) throws MeshException {
        return decode(b, 0, b.length);
    }

    public static Frame decode(byte[] b, int off, int len) throws MeshException {
        if (len < HEADER || b[off] != VERSION) throw new MeshException("bad frame");
        return new Frame(b[off + 1] & 0xFF, b[off + 2] & 0xFF, b[off + 3] & 0xFF,
                Arrays.copyOfRange(b, off + 4, off + 12), Arrays.copyOfRange(b, off + 12, off + 28),
                Arrays.copyOfRange(b, off + 28, off + 44), Arrays.copyOfRange(b, off + HEADER, off + len));
    }

    /**
     * What signatures cover: the header minus the hop count (relays change it) and packet id
     * (a resent key frame gets a new id so it isn't discarded as a duplicate).
     */
    byte[] signedHeader() {
        return new Bytes.Writer().u8(VERSION).u8(type).u8(flags).raw(src).raw(dst).bytes();
    }

    public String pidHex() {
        return Bytes.hex(packetId);
    }
}
