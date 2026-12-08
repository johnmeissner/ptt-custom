/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.config;

import java.util.HashMap;
import java.util.Map;

import me.radiomesh.mesh.Keys;

/** Passphrase keys take a noticeable moment to stretch (PBKDF2), so derive each one once. */
final class KeyCache {
    private static final Map<String, byte[]> CACHE = new HashMap<>();

    private KeyCache() {
    }

    static synchronized byte[] key(String text, String purpose) {
        String k = purpose + "\u0000" + text.trim();
        byte[] v = CACHE.get(k);
        if (v == null) {
            v = Keys.parse(text, purpose);
            CACHE.put(k, v);
        }
        return v.clone();
    }

    static Keys.Talkgroup talkgroup(String name, String keyText) {
        return new Keys.Talkgroup(name, key(keyText, "talkgroup"));
    }

    static Keys.Mesh mesh(String keyText) {
        return new Keys.Mesh(key(keyText, "mesh"));
    }
}
