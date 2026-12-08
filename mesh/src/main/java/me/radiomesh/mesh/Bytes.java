package me.radiomesh.mesh;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Byte helpers: a growable writer and a bounds-checked reader (big-endian). */
public final class Bytes {
    private Bytes() {
    }

    public static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        public Writer u8(int v) {
            out.write(v & 0xFF);
            return this;
        }

        public Writer u16(int v) {
            out.write((v >>> 8) & 0xFF);
            out.write(v & 0xFF);
            return this;
        }

        public Writer u32(long v) {
            for (int i = 3; i >= 0; i--) out.write((int) (v >>> (8 * i)) & 0xFF);
            return this;
        }

        public Writer u64(long v) {
            for (int i = 7; i >= 0; i--) out.write((int) (v >>> (8 * i)) & 0xFF);
            return this;
        }

        public Writer raw(byte[] b) {
            out.write(b, 0, b.length);
            return this;
        }

        public Writer raw(byte[] b, int off, int len) {
            out.write(b, off, len);
            return this;
        }

        /** UTF-8 string with a 1-byte length (truncated to 255 bytes). */
        public Writer str8(String s) {
            byte[] b = utf8Truncate(s == null ? "" : s, 255);
            u8(b.length);
            return raw(b);
        }

        public int size() {
            return out.size();
        }

        public byte[] bytes() {
            return out.toByteArray();
        }
    }

    public static final class Reader {
        private final byte[] b;
        private int p;
        private final int end;

        public Reader(byte[] b) {
            this(b, 0, b.length);
        }

        public Reader(byte[] b, int off, int len) {
            this.b = b;
            this.p = off;
            this.end = off + len;
        }

        private void need(int n) throws MeshException {
            if (n < 0 || p + n > end) throw new MeshException("truncated");
        }

        public int u8() throws MeshException {
            need(1);
            return b[p++] & 0xFF;
        }

        public int u16() throws MeshException {
            need(2);
            int v = ((b[p] & 0xFF) << 8) | (b[p + 1] & 0xFF);
            p += 2;
            return v;
        }

        public long u32() throws MeshException {
            need(4);
            long v = 0;
            for (int i = 0; i < 4; i++) v = (v << 8) | (b[p++] & 0xFF);
            return v;
        }

        public long u64() throws MeshException {
            need(8);
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (b[p++] & 0xFF);
            return v;
        }

        public byte[] raw(int n) throws MeshException {
            need(n);
            byte[] r = Arrays.copyOfRange(b, p, p + n);
            p += n;
            return r;
        }

        public String str8() throws MeshException {
            return new String(raw(u8()), StandardCharsets.UTF_8);
        }

        public int pos() {
            return p;
        }

        public int remaining() {
            return end - p;
        }

        public byte[] rest() throws MeshException {
            return raw(remaining());
        }
    }

    public static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, o, p.length);
            o += p.length;
        }
        return out;
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] utf8Truncate(String s, int max) {
        byte[] b = utf8(s);
        if (b.length <= max) return b;
        int n = max;
        while (n > 0 && (b[n] & 0xC0) == 0x80) n--; // don't cut a UTF-8 sequence
        return Arrays.copyOf(b, n);
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static String hex(byte[] b) {
        return hex(b, 0, b.length);
    }

    public static String hex(byte[] b, int off, int len) {
        char[] c = new char[len * 2];
        for (int i = 0; i < len; i++) {
            c[2 * i] = HEX[(b[off + i] >> 4) & 0xF];
            c[2 * i + 1] = HEX[b[off + i] & 0xF];
        }
        return new String(c);
    }

    public static byte[] unhex(String s) {
        s = s.trim();
        if (s.length() % 2 != 0) throw new IllegalArgumentException("odd hex length");
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16), lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("not hex");
            b[i] = (byte) ((hi << 4) | lo);
        }
        return b;
    }

    public static boolean isZero(byte[] b) {
        int x = 0;
        for (byte v : b) x |= v;
        return x == 0;
    }

    public static boolean prefixEquals(byte[] a, byte[] b, int n) {
        if (a.length < n || b.length < n) return false;
        for (int i = 0; i < n; i++) if (a[i] != b[i]) return false;
        return true;
    }
}
