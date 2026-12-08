package me.radiomesh.mesh;

import java.net.URI;
import java.util.Locale;

/** A coordination server: base URL (https://host[:port]), optional access token and cert pin. */
public final class ServerConfig {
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

    public static String normalize(String u) {
        String s = u == null ? "" : u.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return s;
        if (!s.contains("://")) s = "https://" + s;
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
