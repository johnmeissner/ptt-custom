package me.radiomesh.mesh;

/** A path frames can be sent over: a coordination server, or a direct UDP link to a peer. */
public interface Link {
    enum Kind {
        /** WebSocket to a coordination server (relays to every phone connected to the federation). */
        SERVER,
        /** UDP to a phone found on the local network. */
        LAN,
        /** UDP to a phone through NAT (hole punched with a server's help). */
        DIRECT,
        /** UDP to a configured address (e.g. a site reachable over a VPN). */
        STATIC
    }

    Kind kind();

    /** The phone at the other end, or null for a server. */
    byte[] peer();

    boolean send(byte[] frame);

    boolean isUp();

    String describe();
}
