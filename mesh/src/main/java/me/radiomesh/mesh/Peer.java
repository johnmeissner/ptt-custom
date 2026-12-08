package me.radiomesh.mesh;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Another phone in the mesh, as last announced. A snapshot is handed to the app. */
public final class Peer {
    public enum Via {
        /** Not heard from recently. */
        OFFLINE,
        /** Connected to a coordination server (this one or a federated one). */
        SERVER,
        /** Direct UDP link on the local network. */
        LAN,
        /** Direct UDP link through NAT (private call). */
        DIRECT,
        /** Configured address. */
        STATIC,
        /** Heard through another phone relaying. */
        RELAY
    }

    public final byte[] nodeId;
    public String name;
    public byte[] edPublic;
    public long prekeyId;
    public byte[] prekeyPublic;
    public long announced;
    public List<byte[]> tags = new ArrayList<>();
    public long lastHeard;
    public int hops;
    public Via via = Via.OFFLINE;
    /** Link the last announce arrived on (relay path), if not the server. */
    transient Link path;
    /** Last time a relayed frame from this phone came in through the server (bridged LAN phone). */
    transient long relayedViaServer;
    /** Its latest announce, to pass on to new neighbours. */
    transient byte[] announceFrame;

    Peer(byte[] nodeId) {
        this.nodeId = nodeId;
    }

    public String idHex() {
        return Bytes.hex(nodeId);
    }

    public String shortId() {
        return Bytes.hex(nodeId, 0, 4);
    }

    public boolean isOnline() {
        return via != Via.OFFLINE;
    }

    public boolean inTalkgroup(byte[] tag) {
        for (byte[] t : tags) if (Arrays.equals(t, tag)) return true;
        return false;
    }

    Peer copy() {
        Peer p = new Peer(nodeId);
        p.name = name;
        p.edPublic = edPublic;
        p.prekeyId = prekeyId;
        p.prekeyPublic = prekeyPublic;
        p.announced = announced;
        p.tags = new ArrayList<>(tags);
        p.lastHeard = lastHeard;
        p.hops = hops;
        p.via = via;
        return p;
    }

    public String displayName() {
        return name == null || name.trim().isEmpty() ? shortId() : name;
    }
}
