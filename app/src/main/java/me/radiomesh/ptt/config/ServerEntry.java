/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.config;

import android.text.TextUtils;

import me.radiomesh.mesh.ServerConfig;

/** A coordination server, pushed by MDM or added by the user. */
public final class ServerEntry {
    public long id;
    public String url;
    public String name;
    /** Access token, if the server requires one. */
    public String token;
    /** SHA-256 of the server certificate, for servers without a CA-signed certificate. */
    public String pin;
    public boolean managed;

    public String displayName() {
        return TextUtils.isEmpty(name) ? ServerConfig.normalize(url).replaceFirst("^https?://", "") : name;
    }

    public ServerConfig toConfig() {
        return new ServerConfig(url, name, token, pin, false);
    }
}
