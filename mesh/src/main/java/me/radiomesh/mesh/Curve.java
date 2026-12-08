package me.radiomesh.mesh;

/**
 * X25519 and Ed25519 with raw 32-byte keys. Android (below API 33) has neither in the platform,
 * so the app supplies a BouncyCastle implementation; tests use the JDK's.
 */
public interface Curve {
    /** A random X25519 private key (32 bytes, clamped as the implementation requires). */
    byte[] x25519Private();

    byte[] x25519Public(byte[] priv);

    /** Shared secret; throws if the result is all zero (low-order point). */
    byte[] x25519(byte[] priv, byte[] peerPublic) throws MeshException;

    /** A random Ed25519 private key seed (32 bytes). */
    byte[] ed25519Private();

    byte[] ed25519Public(byte[] priv);

    byte[] sign(byte[] priv, byte[] message);

    boolean verify(byte[] pub, byte[] message, byte[] signature);
}
