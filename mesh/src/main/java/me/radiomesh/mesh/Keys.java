package me.radiomesh.mesh;

import java.util.Base64;

/**
 * Pre-shared symmetric keys, as typed into the app or pushed by MDM. A key is either 32 random
 * bytes (64 hex digits, or base64) or a passphrase, which is stretched with PBKDF2.
 *
 * <ul>
 *   <li>The <b>mesh key</b> decides which phones form one mesh: only phones with the same key
 *       can read announces, link with each other or receive private calls and messages.</li>
 *   <li>Each <b>talkgroup key</b> decides who can hear a talkgroup. The talkgroup's name is just a
 *       local label; phones with the same key are in the same talkgroup.</li>
 * </ul>
 */
public final class Keys {
    public static final int PBKDF2_ITERATIONS = 100_000;

    private Keys() {
    }

    /** Parses a key string into 32 bytes (see class doc). */
    public static byte[] parse(String text, String purpose) {
        String s = text == null ? "" : text.trim();
        if (s.isEmpty()) throw new IllegalArgumentException("empty key");
        if (s.matches("(?i)[0-9a-f]{64}")) return Bytes.unhex(s);
        String b64 = s.startsWith("base64:") ? s.substring(7) : s;
        if (b64.matches("[A-Za-z0-9+/_-]{43}=?")) {
            try {
                byte[] b = b64.contains("-") || b64.contains("_")
                        ? Base64.getUrlDecoder().decode(b64) : Base64.getDecoder().decode(b64);
                if (b.length == 32) return b;
            } catch (IllegalArgumentException ignored) {
                // not base64 after all: treat as a passphrase
            }
        }
        return Crypto.pbkdf2(s, Bytes.utf8("radiomesh-ptt/" + purpose), PBKDF2_ITERATIONS, 32);
    }

    /** A new random key, base64 encoded (for the "Generate" button). */
    public static String generate() {
        return Base64.getEncoder().encodeToString(Crypto.random(32));
    }

    /** Keys derived from the mesh key. */
    public static final class Mesh {
        public final byte[] key;
        /** Namespace on coordination servers; reveals nothing about the key. */
        public final byte[] networkId;
        final byte[] announceKey;
        final byte[] linkKey;
        final byte[] controlKey;

        public Mesh(byte[] key) {
            if (key.length != 32) throw new IllegalArgumentException("mesh key must be 32 bytes");
            this.key = key.clone();
            networkId = Crypto.hkdf(null, key, "ptt network id v1", 16);
            announceKey = Crypto.hkdf(null, key, "ptt announce v1", 32);
            linkKey = Crypto.hkdf(null, key, "ptt link v1", 32);
            controlKey = Crypto.hkdf(null, key, "ptt control v1", 32);
        }

        public static Mesh fromText(String text) {
            return new Mesh(parse(text, "mesh"));
        }

        public String networkIdHex() {
            return Bytes.hex(networkId);
        }
    }

    /** A talkgroup: local name plus its key and the routing tag derived from the key. */
    public static final class Talkgroup {
        public final String name;
        public final byte[] key;
        /** 16-byte routing tag: servers and relays route on it without learning the key or name. */
        public final byte[] tag;

        public Talkgroup(String name, byte[] key) {
            if (key.length != 32) throw new IllegalArgumentException("talkgroup key must be 32 bytes");
            this.name = name;
            this.key = key.clone();
            this.tag = Crypto.hkdf(null, key, "ptt talkgroup tag v1", 16);
        }

        public static Talkgroup fromText(String name, String keyText) {
            return new Talkgroup(name, parse(keyText, "talkgroup"));
        }

        public String tagHex() {
            return Bytes.hex(tag);
        }
    }
}
