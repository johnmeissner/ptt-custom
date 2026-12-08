/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.crypto;

import org.bouncycastle.math.ec.rfc7748.X25519;
import org.bouncycastle.math.ec.rfc8032.Ed25519;

import me.radiomesh.mesh.Crypto;
import me.radiomesh.mesh.Curve;
import me.radiomesh.mesh.MeshException;

/** X25519 / Ed25519 from BouncyCastle (Android has them built in only from API 33). */
public final class BcCurve implements Curve {
    public static final BcCurve INSTANCE = new BcCurve();

    private BcCurve() {
        Ed25519.precompute();
        X25519.precompute();
    }

    @Override
    public byte[] x25519Private() {
        byte[] k = new byte[X25519.SCALAR_SIZE];
        X25519.generatePrivateKey(Crypto.RANDOM, k);
        return k;
    }

    @Override
    public byte[] x25519Public(byte[] priv) {
        byte[] pub = new byte[X25519.POINT_SIZE];
        X25519.generatePublicKey(priv, 0, pub, 0);
        return pub;
    }

    @Override
    public byte[] x25519(byte[] priv, byte[] peerPublic) throws MeshException {
        if (peerPublic == null || peerPublic.length != X25519.POINT_SIZE) throw new MeshException("bad public key");
        byte[] out = new byte[X25519.POINT_SIZE];
        if (!X25519.calculateAgreement(priv, 0, peerPublic, 0, out, 0)) throw new MeshException("bad public key");
        return out;
    }

    @Override
    public byte[] ed25519Private() {
        byte[] sk = new byte[Ed25519.SECRET_KEY_SIZE];
        Ed25519.generatePrivateKey(Crypto.RANDOM, sk);
        return sk;
    }

    @Override
    public byte[] ed25519Public(byte[] priv) {
        byte[] pk = new byte[Ed25519.PUBLIC_KEY_SIZE];
        Ed25519.generatePublicKey(priv, 0, pk, 0);
        return pk;
    }

    @Override
    public byte[] sign(byte[] priv, byte[] message) {
        byte[] sig = new byte[Ed25519.SIGNATURE_SIZE];
        Ed25519.sign(priv, 0, message, 0, message.length, sig, 0);
        return sig;
    }

    @Override
    public boolean verify(byte[] pub, byte[] message, byte[] signature) {
        if (pub == null || pub.length != Ed25519.PUBLIC_KEY_SIZE || signature == null
                || signature.length != Ed25519.SIGNATURE_SIZE) {
            return false;
        }
        try {
            return Ed25519.verify(signature, 0, pub, 0, message, 0, message.length);
        } catch (RuntimeException e) {
            return false;
        }
    }
}
