package me.radiomesh.mesh;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Locale;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Minimal WebSocket client (RFC 6455) on a plain socket. Kept dependency-free so the same code
 * runs on Android and in JVM tests, and so pings from the server are answered straight from the
 * reader thread: the phone needs no timers of its own to keep the connection alive.
 */
public final class WsClient {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_MESSAGE = 256 * 1024;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private volatile boolean closed;

    private WsClient(Socket socket) throws IOException {
        this.socket = socket;
        this.in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
        this.out = socket.getOutputStream();
    }

    /**
     * @param pinSha256 optional SHA-256 of the server certificate (hex) for self-signed servers;
     *                  when set, a matching certificate is accepted even if not CA-signed
     */
    public static WsClient connect(URI uri, String pinSha256, int timeoutMs) throws IOException {
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        boolean tls = scheme.equals("wss") || scheme.equals("https");
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        Socket s;
        if (tls) {
            SSLSocketFactory f = socketFactory(pinSha256);
            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(host, port), timeoutMs);
            SSLSocket ssl = (SSLSocket) f.createSocket(raw, host, port, true);
            SSLParameters p = ssl.getSSLParameters();
            if (pinSha256 == null || pinSha256.isEmpty()) p.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(p);
            ssl.setSoTimeout(timeoutMs);
            ssl.startHandshake();
            s = ssl;
        } else {
            s = new Socket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
        }
        s.setTcpNoDelay(true);
        s.setKeepAlive(false); // keepalive is the server's ping, on its schedule
        s.setSoTimeout(timeoutMs);
        WsClient c = new WsClient(s);
        try {
            c.handshake(uri, host, port, tls);
        } catch (IOException e) {
            c.close();
            throw e;
        }
        s.setSoTimeout(0);
        return c;
    }

    static SSLSocketFactory socketFactory(String pinSha256) throws IOException {
        if (pinSha256 == null || pinSha256.trim().isEmpty()) {
            return (SSLSocketFactory) SSLSocketFactory.getDefault();
        }
        String pin = pinSha256.replace(":", "").trim().toLowerCase(Locale.ROOT);
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init((KeyStore) null);
            X509TrustManager system = null;
            for (TrustManager tm : tmf.getTrustManagers()) {
                if (tm instanceof X509TrustManager) system = (X509TrustManager) tm;
            }
            final X509TrustManager sys = system;
            X509TrustManager pinned = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    throw new CertificateException("not a server");
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    try {
                        byte[] d = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                        if (Bytes.hex(d).equals(pin)) return;
                    } catch (java.security.NoSuchAlgorithmException e) {
                        throw new CertificateException(e);
                    }
                    if (sys == null) throw new CertificateException("certificate does not match pin");
                    sys.checkServerTrusted(chain, authType);
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return sys != null ? sys.getAcceptedIssuers() : new X509Certificate[0];
                }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{pinned}, null);
            return ctx.getSocketFactory();
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private void handshake(URI uri, String host, int port, boolean tls) throws IOException {
        String key = Base64.getEncoder().encodeToString(Crypto.random(16));
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        boolean defPort = port == (tls ? 443 : 80);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (defPort ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n"
                + "User-Agent: radiomesh-ptt\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String status = readLine();
        if (!status.startsWith("HTTP/1.1 101")) throw new IOException("WebSocket upgrade refused: " + status);
        String expect;
        try {
            expect = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        boolean ok = false;
        for (String line; !(line = readLine()).isEmpty(); ) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")
                    && line.substring(c + 1).trim().equals(expect)) {
                ok = true;
            }
        }
        if (!ok) throw new IOException("bad WebSocket accept");
    }

    private String readLine() throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("header too long");
        }
        if (c == -1) throw new EOFException();
        return b.toString("US-ASCII");
    }

    private void readFully(byte[] b) throws IOException {
        int o = 0;
        while (o < b.length) {
            int n = in.read(b, o, b.length - o);
            if (n < 0) throw new EOFException();
            o += n;
        }
    }

    /** Blocks for the next binary/text message; answers pings itself. */
    public byte[] read() throws IOException {
        ByteArrayOutputStream msg = null;
        while (true) {
            int b0 = in.read();
            int b1 = in.read();
            if (b0 < 0 || b1 < 0) throw new EOFException();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0F;
            long len = b1 & 0x7F;
            if (len == 126) {
                byte[] l = new byte[2];
                readFully(l);
                len = ((l[0] & 0xFF) << 8) | (l[1] & 0xFF);
            } else if (len == 127) {
                byte[] l = new byte[8];
                readFully(l);
                len = 0;
                for (byte x : l) len = (len << 8) | (x & 0xFF);
            }
            if (len > MAX_MESSAGE) throw new IOException("message too large");
            byte[] mask = null;
            if ((b1 & 0x80) != 0) {
                mask = new byte[4];
                readFully(mask);
            }
            byte[] payload = new byte[(int) len];
            readFully(payload);
            if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            switch (op) {
                case 0x9: // ping
                    sendFrame(0xA, payload);
                    continue;
                case 0xA: // pong
                    continue;
                case 0x8:
                    throw new EOFException("closed by server");
                case 0x0:
                case 0x1:
                case 0x2:
                    if (msg == null) msg = new ByteArrayOutputStream();
                    msg.write(payload);
                    if (msg.size() > MAX_MESSAGE) throw new IOException("message too large");
                    if (fin) return msg.toByteArray();
                    continue;
                default:
                    throw new IOException("bad opcode " + op);
            }
        }
    }

    public void send(byte[] data) throws IOException {
        sendFrame(0x2, data);
    }

    private void sendFrame(int op, byte[] data) throws IOException {
        int n = data.length;
        byte[] hdr;
        if (n < 126) {
            hdr = new byte[]{(byte) (0x80 | op), (byte) (0x80 | n)};
        } else if (n <= 0xFFFF) {
            hdr = new byte[]{(byte) (0x80 | op), (byte) (0x80 | 126), (byte) (n >> 8), (byte) n};
        } else {
            hdr = new byte[10];
            hdr[0] = (byte) (0x80 | op);
            hdr[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) hdr[2 + i] = (byte) ((long) n >>> (8 * (7 - i)));
        }
        byte[] mask = Crypto.random(4);
        byte[] frame = new byte[hdr.length + 4 + n];
        System.arraycopy(hdr, 0, frame, 0, hdr.length);
        System.arraycopy(mask, 0, frame, hdr.length, 4);
        for (int i = 0; i < n; i++) frame[hdr.length + 4 + i] = (byte) (data[i] ^ mask[i & 3]);
        synchronized (writeLock) {
            if (closed) throw new IOException("closed");
            out.write(frame);
            out.flush();
        }
    }

    public void close() {
        if (closed) return;
        try {
            sendFrame(0x8, new byte[]{0x03, (byte) 0xE8});
        } catch (IOException ignored) {
        }
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    public boolean isClosed() {
        return closed || socket.isClosed();
    }
}
