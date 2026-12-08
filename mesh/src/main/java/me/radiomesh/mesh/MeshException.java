package me.radiomesh.mesh;

/** A frame or key that couldn't be parsed, authenticated or decrypted. */
public class MeshException extends Exception {
    public MeshException(String message) {
        super(message);
    }

    public MeshException(String message, Throwable cause) {
        super(message, cause);
    }
}
