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
    /** With via SERVER (or RELAY bridged through it): the server this phone is connected to, as configured. */
    public String viaServer;
    /** With via SERVER: the server the peer is connected to (its server ID), if the server said. */
    public String peerServer;
    /** True if the peer is connected to the same server as this phone. */
    public boolean sameServer;
    /** With via RELAY: the phone passing its traffic on, if known. */
    public String relayName;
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
        p.viaServer = viaServer;
        p.peerServer = peerServer;
        p.sameServer = sameServer;
        p.relayName = relayName;
        return p;
    }

    /**
     * How this phone reaches the peer, in words: "Local network (direct)", "Through server PTT 1",
     * "Through server PTT 1 → ptt2", "Relayed by Bob", "Direct over the internet", "Fixed address".
     */
    public String route() {
        switch (via) {
            case LAN:
                return "Local network (direct)";
            case STATIC:
                return "Direct (fixed address)";
            case DIRECT:
                return "Direct over the internet";
            case SERVER:
                if (viaServer == null) return "Through server";
                if (peerServer == null || peerServer.isEmpty() || sameServer) return "Through server " + viaServer;
                return "Through server " + viaServer + " → " + peerServer;
            case RELAY:
                if (relayName != null) return "Relayed by " + relayName;
                return viaServer != null ? "Relayed by a phone on server " + viaServer : "Relayed";
            default:
                return "Offline";
        }
    }

    public String displayName() {
        return name == null || name.trim().isEmpty() ? shortId() : name;
    }
}
