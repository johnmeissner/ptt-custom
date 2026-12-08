/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.config;

import me.radiomesh.mesh.Keys;

/**
 * A talkgroup: a local name and the symmetric key that decides who is in it. Phones with the
 * same key hear each other, whatever they call the talkgroup.
 */
public final class TalkgroupEntry {
    public long id;
    public String name;
    /** Passphrase, 64 hex digits or base64 of 32 bytes. */
    public String key;
    /** Selected when nothing else has been chosen yet. */
    public boolean isDefault;
    public boolean managed;

    private transient Keys.Talkgroup derived;
    private transient String derivedFrom;

    /** The derived key material (passphrases are stretched once and cached). */
    public synchronized Keys.Talkgroup keys() {
        String from = name + "\u0000" + key;
        if (derived == null || !from.equals(derivedFrom)) {
            derived = KeyCache.talkgroup(name, key);
            derivedFrom = from;
        }
        return derived;
    }
}
