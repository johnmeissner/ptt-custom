package me.radiomesh.mesh;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.EdECPublicKey;
import java.security.interfaces.XECPublicKey;
import java.security.spec.EdECPoint;
import java.security.spec.EdECPublicKeySpec;
import java.security.spec.NamedParameterSpec;
import java.security.spec.XECPrivateKeySpec;
import java.security.spec.XECPublicKeySpec;

import javax.crypto.KeyAgreement;

/** Curve using the JDK's own X25519/Ed25519 (Java 15+), for tests on the JVM. */
public final class JdkCurve implements Curve {
    /** A SecureRandom that returns fixed bytes, to derive a key pair from a known private key. */
    private static SecureRandom fixed(byte[] seed) {
        return new SecureRandom() {
            @Override
            public void nextBytes(byte[] bytes) {
                System.arraycopy(seed, 0, bytes, 0, Math.min(seed.length, bytes.length));
            }
        };
    }

    private static byte[] le32(BigInteger v) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[32];
        for (int i = 0; i < 32 && i < be.length; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    private static BigInteger fromLe(byte[] le) {
        byte[] be = new byte[le.length + 1];
        for (int i = 0; i < le.length; i++) be[le.length - i] = le[i];
        return new BigInteger(be);
    }

    @Override
    public byte[] x25519Private() {
        return Crypto.random(32);
    }

    @Override
    public byte[] x25519Public(byte[] priv) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("XDH");
            g.initialize(NamedParameterSpec.X25519, fixed(priv));
            KeyPair kp = g.generateKeyPair();
            return le32(((XECPublicKey) kp.getPublic()).getU());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public byte[] x25519(byte[] priv, byte[] peerPublic) throws MeshException {
        try {
            KeyFactory kf = KeyFactory.getInstance("XDH");
            PrivateKey sk = kf.generatePrivate(new XECPrivateKeySpec(NamedParameterSpec.X25519, priv));
            byte[] u = peerPublic.clone();
            u[31] &= 0x7F;
            PublicKey pk = kf.generatePublic(new XECPublicKeySpec(NamedParameterSpec.X25519, fromLe(u)));
            KeyAgreement ka = KeyAgreement.getInstance("XDH");
            ka.init(sk);
            ka.doPhase(pk, true);
            byte[] s = ka.generateSecret();
            if (Bytes.isZero(s)) throw new MeshException("bad public key");
            return s;
        } catch (MeshException e) {
            throw e;
        } catch (Exception e) {
            throw new MeshException("x25519 failed", e);
        }
    }

    @Override
    public byte[] ed25519Private() {
        return Crypto.random(32);
    }

    private static KeyPair edPair(byte[] seed) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
            g.initialize(NamedParameterSpec.ED25519, fixed(seed));
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public byte[] ed25519Public(byte[] priv) {
        EdECPoint p = ((EdECPublicKey) edPair(priv).getPublic()).getPoint();
        byte[] out = le32(p.getY());
        if (p.isXOdd()) out[31] |= (byte) 0x80;
        return out;
    }

    @Override
    public byte[] sign(byte[] priv, byte[] message) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(edPair(priv).getPrivate());
            s.update(message);
            return s.sign();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean verify(byte[] pub, byte[] message, byte[] signature) {
        try {
            byte[] y = pub.clone();
            boolean xOdd = (y[31] & 0x80) != 0;
            y[31] &= 0x7F;
            PublicKey pk = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new EdECPublicKeySpec(NamedParameterSpec.ED25519, new EdECPoint(xOdd, fromLe(y))));
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(pk);
            s.update(message);
            return s.verify(signature);
        } catch (Exception e) {
            return false;
        }
    }
}
