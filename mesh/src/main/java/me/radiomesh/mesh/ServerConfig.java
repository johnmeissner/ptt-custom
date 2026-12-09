package me.radiomesh.mesh;

import java.net.URI;
import java.util.Locale;

/** A coordination server: base URL (https://host[:port]), optional access token and cert pin. */
public final class ServerConfig {
    /** Port used when an https address gives none. */
    public static final int DEFAULT_PORT = 8443;

    public final String url;
    public final String name;
    public final String token;
    public final String pinSha256;
    /** Learned from another server (federation gossip) rather than configured. */
    public final boolean learned;

    public ServerConfig(String url, String name, String token, String pinSha256, boolean learned) {
        this.url = normalize(url);
        this.name = name == null || name.trim().isEmpty() ? host(this.url) : name.trim();
        this.token = token == null ? "" : token.trim();
        this.pinSha256 = pinSha256 == null ? "" : pinSha256.trim();
        this.learned = learned;
    }

    public ServerConfig(String url) {
        this(url, null, null, null, false);
    }

    public static String normalize(String in) {
        String s = in == null ? "" : in.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return s;
        if (!s.contains("://")) s = "https://" + s;
        if (s.regionMatches(true, 0, "https://", 0, 8)) {
            try {
                URI u = URI.create(s);
                if (u.getPort() < 0 && u.getHost() != null) {
                    int end = s.indexOf('/', 8);
                    String auth = end < 0 ? s.substring(8) : s.substring(8, end);
                    String rest = end < 0 ? "" : s.substring(end);
                    s = "https://" + auth + ":" + DEFAULT_PORT + rest;
                }
            } catch (IllegalArgumentException ignored) {
                // leave as typed; connecting reports the error
            }
        }
        return s;
    }

    static String host(String url) {
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return url;
        }
    }

    public URI wsUri() {
        String s = url.toLowerCase(Locale.ROOT).startsWith("http://")
                ? "ws://" + url.substring(7) : "wss://" + url.substring(url.indexOf("://") + 3);
        return URI.create(s + "/v1/ws");
    }

    public URI pingUri() {
        return URI.create(url + "/v1/ping");
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ServerConfig && ((ServerConfig) o).url.equalsIgnoreCase(url);
    }

    @Override
    public int hashCode() {
        return url.toLowerCase(Locale.ROOT).hashCode();
    }

    @Override
    public String toString() {
        return name;
    }
}
