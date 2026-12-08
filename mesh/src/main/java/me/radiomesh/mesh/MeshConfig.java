package me.radiomesh.mesh;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

/** Everything a {@link MeshNode} needs from the app's settings. Immutable once built. */
public final class MeshConfig {
    public final Keys.Mesh mesh;
    public final String name;
    public final List<Keys.Talkgroup> talkgroups;
    public final List<ServerConfig> servers;
    /** Phones/sites reachable directly at a fixed address (e.g. over a VPN). */
    public final List<InetSocketAddress> staticPeers;
    public final int udpPort;
    /** Find other phones on the local network (UDP broadcast beacons). */
    public final boolean lanDiscovery;
    /** Pass frames on for others (LAN phones without internet, other LAN segments). */
    public final boolean relay;
    /** Also try servers learned from the federation when the configured ones fail. */
    public final boolean useLearnedServers;
    /** Try a direct (hole-punched) path for private calls. */
    public final boolean directPrivateCalls;
    public final long prekeyRetentionMs;

    private MeshConfig(Builder b) {
        mesh = b.mesh;
        name = b.name;
        talkgroups = new ArrayList<>(b.talkgroups);
        servers = new ArrayList<>(b.servers);
        staticPeers = new ArrayList<>(b.staticPeers);
        udpPort = b.udpPort;
        lanDiscovery = b.lanDiscovery;
        relay = b.relay;
        useLearnedServers = b.useLearnedServers;
        directPrivateCalls = b.directPrivateCalls;
        prekeyRetentionMs = b.prekeyRetentionMs;
    }

    public Keys.Talkgroup talkgroupByTag(byte[] tag) {
        for (Keys.Talkgroup t : talkgroups) if (java.util.Arrays.equals(t.tag, tag)) return t;
        return null;
    }

    public static final class Builder {
        private Keys.Mesh mesh;
        private String name = "Radio";
        private final List<Keys.Talkgroup> talkgroups = new ArrayList<>();
        private final List<ServerConfig> servers = new ArrayList<>();
        private final List<InetSocketAddress> staticPeers = new ArrayList<>();
        private int udpPort = MeshNode.DEFAULT_UDP_PORT;
        private boolean lanDiscovery = true;
        private boolean relay = true;
        private boolean useLearnedServers = true;
        private boolean directPrivateCalls = true;
        private long prekeyRetentionMs = 24 * Identity.ROTATE_MS;

        public Builder(Keys.Mesh mesh) {
            this.mesh = mesh;
        }

        public Builder name(String n) {
            name = n;
            return this;
        }

        public Builder talkgroup(Keys.Talkgroup t) {
            for (Keys.Talkgroup e : talkgroups) if (java.util.Arrays.equals(e.tag, t.tag)) return this;
            talkgroups.add(t);
            return this;
        }

        public Builder server(ServerConfig s) {
            if (!s.url.isEmpty() && !servers.contains(s)) servers.add(s);
            return this;
        }

        public Builder staticPeer(InetSocketAddress a) {
            staticPeers.add(a);
            return this;
        }

        public Builder udpPort(int p) {
            udpPort = p;
            return this;
        }

        public Builder lanDiscovery(boolean v) {
            lanDiscovery = v;
            return this;
        }

        public Builder relay(boolean v) {
            relay = v;
            return this;
        }

        public Builder useLearnedServers(boolean v) {
            useLearnedServers = v;
            return this;
        }

        public Builder directPrivateCalls(boolean v) {
            directPrivateCalls = v;
            return this;
        }

        public Builder prekeyRetentionHours(int h) {
            prekeyRetentionMs = Math.max(1, h) * Identity.ROTATE_MS;
            return this;
        }

        public MeshConfig build() {
            return new MeshConfig(this);
        }
    }
}
