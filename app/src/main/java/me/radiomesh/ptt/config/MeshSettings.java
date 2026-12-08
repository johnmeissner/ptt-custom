/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.config;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import me.radiomesh.mesh.Identity;
import me.radiomesh.mesh.Keys;
import me.radiomesh.mesh.MeshConfig;
import me.radiomesh.mesh.MeshException;
import me.radiomesh.mesh.MeshNode;
import me.radiomesh.mesh.ServerConfig;
import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.crypto.BcCurve;
import me.radiomesh.ptt.managed.ManagedConfig;

/** Turns the app's settings, stores and MDM policy into a {@link MeshConfig}; keeps the identity. */
public final class MeshSettings {
    private static final String TAG = "MeshSettings";
    private static final String IDENTITY_FILE = "identity.bin";

    private MeshSettings() {
    }

    /** The mesh key text in effect (policy first), or null if none is set yet. */
    public static String meshKeyText(Context c) {
        String k = ManagedConfig.meshKey(c);
        if (k != null) return k;
        String u = Prefs.string(c, Prefs.MESH_KEY, "");
        return TextUtils.isEmpty(u == null ? null : u.trim()) ? null : u.trim();
    }

    public static boolean meshKeyManaged(Context c) {
        return ManagedConfig.meshKey(c) != null;
    }

    public static Keys.Mesh meshKeys(Context c) {
        String k = meshKeyText(c);
        return k == null ? null : KeyCache.mesh(k);
    }

    /** Builds the mesh configuration; null if no mesh key has been set. Slow the first time (key stretching). */
    public static MeshConfig build(Context c) {
        Keys.Mesh mesh = meshKeys(c);
        if (mesh == null) return null;
        MeshConfig.Builder b = new MeshConfig.Builder(mesh)
                .name(Prefs.username(c))
                .udpPort(Prefs.integer(c, Prefs.UDP_PORT, MeshNode.DEFAULT_UDP_PORT))
                .lanDiscovery(Prefs.bool(c, Prefs.LAN_DISCOVERY, true))
                .relay(Prefs.bool(c, Prefs.RELAY, true))
                .directPrivateCalls(Prefs.bool(c, Prefs.DIRECT_PRIVATE, true))
                .useLearnedServers(Prefs.bool(c, Prefs.USE_LEARNED_SERVERS, true))
                .prekeyRetentionHours(Prefs.integer(c, Prefs.PREKEY_RETENTION, 24));
        for (TalkgroupEntry t : TalkgroupStore.all(c)) {
            try {
                b.talkgroup(t.keys());
            } catch (IllegalArgumentException e) {
                Log.w(TAG, "Bad key for talkgroup " + t.name);
            }
        }
        for (ServerEntry s : ServerStore.all(c)) b.server(s.toConfig());
        if (Prefs.bool(c, Prefs.USE_LEARNED_SERVERS, true)) {
            // Learned servers go after the configured ones; MeshNode probes and orders them all.
            String token = "";
            for (ServerEntry s : ServerStore.all(c)) if (!TextUtils.isEmpty(s.token)) token = s.token;
            for (String u : ServerStore.learned(c)) b.server(new ServerConfig(u, null, token, null, true));
        }
        for (InetSocketAddress a : staticPeers(Prefs.string(c, Prefs.MESH_PEERS, ""))) b.staticPeer(a);
        return b.build();
    }

    /** "host:port" entries separated by ; , new lines or spaces. */
    public static List<InetSocketAddress> staticPeers(String s) {
        List<InetSocketAddress> out = new ArrayList<>();
        if (s == null) return out;
        for (String part : s.split("[;,\\s]+")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int colon = p.lastIndexOf(':');
            String host = p;
            int port = MeshNode.DEFAULT_UDP_PORT;
            if (colon > 0 && p.indexOf(':') == colon) {
                host = p.substring(0, colon);
                try {
                    port = Integer.parseInt(p.substring(colon + 1));
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            out.add(InetSocketAddress.createUnresolved(host, port));
        }
        return out;
    }

    // ------------------------------------------------------------------ identity

    public static synchronized Identity loadIdentity(Context c) {
        File f = new File(c.getNoBackupFilesDir(), IDENTITY_FILE);
        if (f.exists()) {
            try {
                return Identity.deserialize(BcCurve.INSTANCE, Files.readAllBytes(f.toPath()));
            } catch (IOException | MeshException e) {
                Log.e(TAG, "Identity unreadable; making a new one", e);
            }
        }
        Identity id = Identity.create(BcCurve.INSTANCE);
        saveIdentity(c, id);
        return id;
    }

    public static synchronized void saveIdentity(Context c, Identity id) {
        File f = new File(c.getNoBackupFilesDir(), IDENTITY_FILE);
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(id.serialize());
            out.getFD().sync();
        } catch (IOException e) {
            Log.e(TAG, "Couldn't save identity", e);
            return;
        }
        if (!tmp.renameTo(f)) Log.e(TAG, "Couldn't replace identity file");
    }
}
