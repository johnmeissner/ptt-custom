/*
 * Mesh PTT
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package me.radiomesh.ptt.managed;

import android.content.Context;
import android.content.RestrictionsManager;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.config.ServerEntry;
import me.radiomesh.ptt.config.TalkgroupEntry;

/**
 * Android Enterprise managed configuration ("MDM app restrictions").
 *
 * <ul>
 *   <li>{@code mesh_key}: the mesh key. When set, users can't change it.</li>
 *   <li>{@code managed_talkgroups}: talkgroups (name, key, default). Read live from the policy.</li>
 *   <li>{@code managed_servers}: coordination servers (url, name, token, pin). Read live.</li>
 *   <li>Every app setting: restriction key = preference key. Only keys present in the policy
 *       are applied; {@code lock_managed_settings} greys them out in Settings.</li>
 * </ul>
 * The schema is res/xml/app_restrictions.xml; see MDM.md.
 */
public final class ManagedConfig {
    private static final String TAG = "ManagedConfig";

    public static final String KEY_SERVERS = "managed_servers";
    public static final String KEY_TALKGROUPS = "managed_talkgroups";
    public static final String KEY_MESH_KEY = "mesh_key";
    public static final String KEY_ALLOW_USER_SERVERS = "allow_user_servers";
    public static final String KEY_ALLOW_USER_TALKGROUPS = "allow_user_talkgroups";
    public static final String KEY_LOCK_SETTINGS = "lock_managed_settings";
    public static final String KEY_HIDE_SETTINGS = "hide_settings";

    private static final String PREFS = "managed_state";
    private static final String PREF_MANAGED_KEYS = "managed_keys";

    private enum Type {BOOL, INT, STRING}

    private static final class Spec {
        final Type type;
        final int min, max;
        final List<String> choices;
        /** Store ints as strings (for ListPreference/EditTextPreference-backed settings). */
        final boolean intAsString;

        Spec(Type type, int min, int max, List<String> choices, boolean intAsString) {
            this.type = type;
            this.min = min;
            this.max = max;
            this.choices = choices;
            this.intAsString = intAsString;
        }
    }

    private static final Map<String, Spec> SPECS = new LinkedHashMap<>();

    private static void bool(String k) {
        SPECS.put(k, new Spec(Type.BOOL, 0, 0, null, false));
    }

    private static void integer(String k, int min, int max, boolean asString) {
        SPECS.put(k, new Spec(Type.INT, min, max, null, asString));
    }

    private static void choice(String k, String... v) {
        SPECS.put(k, new Spec(Type.STRING, 0, 0, Arrays.asList(v), false));
    }

    private static void text(String k) {
        SPECS.put(k, new Spec(Type.STRING, 0, 0, null, false));
    }

    static {
        text(Prefs.USERNAME);
        bool(Prefs.AUTO_CONNECT_LAST);
        bool(Prefs.KEEP_SCREEN_ON);
        bool(Prefs.START_ON_BOOT);
        bool(Prefs.LAN_DISCOVERY);
        bool(Prefs.RELAY);
        bool(Prefs.DIRECT_PRIVATE);
        bool(Prefs.USE_LEARNED_SERVERS);
        text(Prefs.MESH_PEERS);
        integer(Prefs.UDP_PORT, 1024, 65535, true);
        integer(Prefs.PREKEY_RETENTION, 1, 168, true);
        bool(Prefs.SCAN_ALL);
        integer(Prefs.PRIVATE_HANG, 5, 600, true);
        bool(Prefs.PTT_TOGGLE);
        integer(Prefs.TALK_KEY, -1, 65535, false); // vendor keys go past 1000 (XCover PTT = 1015)
        bool(Prefs.TX_TONES);
        bool(Prefs.RX_TONES);
        bool(Prefs.VIBRATE);
        integer(Prefs.TX_TIMEOUT, 0, 3600, true);
        bool(Prefs.ALERT_ENABLED);
        bool(Prefs.ALERT_SOUND);
        bool(Prefs.ALERT_VIBRATE);
        integer(Prefs.ALERT_DURATION, 1, 120, true);
        bool(Prefs.ALERTS_TAB);
        bool(Prefs.ALERT_FREE_TEXT);
        choice(Prefs.ALERT_FREE_TEXT_LEVEL, "choose", "alarm", "notice", "text");
        integer(Prefs.EMERGENCY_KEY, -1, 65535, false);
        integer(Prefs.EMERGENCY_HOLD, 0, 10, true);
        text(Prefs.EMERGENCY_TEXT);
        choice(Prefs.EMERGENCY_TARGET, "current", "all");
        bool(Prefs.HALF_DUPLEX);
        integer(Prefs.INPUT_BITRATE, 6000, 64000, true);
        choice(Prefs.FRAMES_PER_PACKET, "1", "2", "3", "4", "6");
        bool(Prefs.PREPROCESSOR);
        integer(Prefs.INPUT_VOLUME, 0, 200, false);
        integer(Prefs.OUTPUT_VOLUME, 0, 200, false);
        bool(Prefs.BT_AUTO_SCO);
        bool(Prefs.BT_SCO_ON_DEMAND);
        bool(Prefs.BT_MEDIA_BUTTON_PTT);
        choice(Prefs.BT_MEDIA_BUTTON_MODE, "toggle", "hold");
        bool(Prefs.BLE_ENABLED);
        text(Prefs.BLE_NAME);
        text(Prefs.BLE_CHAR);
        text(Prefs.BLE_PRESS);
        text(Prefs.BLE_RELEASE);
    }

    private ManagedConfig() {
    }

    public static Bundle restrictions(Context context) {
        RestrictionsManager rm = (RestrictionsManager) context.getSystemService(Context.RESTRICTIONS_SERVICE);
        Bundle b = rm != null ? rm.getApplicationRestrictions() : null;
        return b != null ? b : new Bundle();
    }

    public static boolean isManaged(Context context) {
        return !restrictions(context).isEmpty();
    }

    public static boolean allowUserServers(Context context) {
        return restrictions(context).getBoolean(KEY_ALLOW_USER_SERVERS, true);
    }

    public static boolean allowUserTalkgroups(Context context) {
        return restrictions(context).getBoolean(KEY_ALLOW_USER_TALKGROUPS, true);
    }

    public static boolean hideSettings(Context context) {
        return restrictions(context).getBoolean(KEY_HIDE_SETTINGS, false);
    }

    /** The mesh key from the policy, or null if the policy doesn't set one. */
    public static String meshKey(Context context) {
        String k = restrictions(context).getString(KEY_MESH_KEY);
        return TextUtils.isEmpty(k == null ? null : k.trim()) ? null : k.trim();
    }

    /** True if this preference key is set by policy and locked (default lock = true). */
    public static boolean isLocked(Context context, String key) {
        Bundle r = restrictions(context);
        return r.getBoolean(KEY_LOCK_SETTINGS, true) && SPECS.containsKey(key) && r.containsKey(key);
    }

    /** Stable negative IDs for managed entries, so they never collide with user entries. */
    private static long idForKey(String key) {
        long h = 1125899906842597L;
        for (int i = 0; i < key.length(); i++) h = 31 * h + key.charAt(i);
        return -(Math.abs(h % 1_000_000_000_000L) + 2);
    }

    private static Bundle[] bundles(Context context, String key) {
        Parcelable[] entries = restrictions(context).getParcelableArray(key);
        if (entries == null) return new Bundle[0];
        List<Bundle> out = new ArrayList<>();
        for (Parcelable p : entries) if (p instanceof Bundle) out.add((Bundle) p);
        return out.toArray(new Bundle[0]);
    }

    public static List<ServerEntry> readServers(Context context) {
        List<ServerEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Bundle b : bundles(context, KEY_SERVERS)) {
            String url = trim(b.getString("url"));
            if (TextUtils.isEmpty(url)) url = trim(b.getString("host")); // "host" also accepted
            if (TextUtils.isEmpty(url)) {
                Log.w(TAG, "Skipping managed server without url");
                continue;
            }
            ServerEntry s = new ServerEntry();
            s.url = me.radiomesh.mesh.ServerConfig.normalize(url);
            if (!seen.add(s.url.toLowerCase(Locale.ROOT))) continue;
            s.id = idForKey("srv:" + s.url);
            s.managed = true;
            s.name = trim(b.getString("server_name"));
            if (TextUtils.isEmpty(s.name)) s.name = trim(b.getString("name"));
            s.token = trim(b.getString("token"));
            s.pin = trim(b.getString("pin_sha256"));
            out.add(s);
        }
        return out;
    }

    public static List<TalkgroupEntry> readTalkgroups(Context context) {
        List<TalkgroupEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Bundle b : bundles(context, KEY_TALKGROUPS)) {
            String name = trim(b.getString("name"));
            String key = b.getString("key");
            if (TextUtils.isEmpty(name) || TextUtils.isEmpty(key == null ? null : key.trim())) {
                Log.w(TAG, "Skipping managed talkgroup without name or key");
                continue;
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) continue;
            TalkgroupEntry t = new TalkgroupEntry();
            t.id = idForKey("tg:" + name);
            t.managed = true;
            t.name = name;
            t.key = key.trim();
            t.isDefault = b.getBoolean("default", false);
            out.add(t);
        }
        return out;
    }

    /** Writes policy-set values into the app's SharedPreferences (only changed values). */
    public static synchronized void syncSettings(Context context) {
        Bundle r = restrictions(context);
        SharedPreferences prefs = Prefs.get(context);
        SharedPreferences.Editor ed = prefs.edit();
        Set<String> managedNow = new HashSet<>();
        for (Map.Entry<String, Spec> e : SPECS.entrySet()) {
            String key = e.getKey();
            Spec spec = e.getValue();
            if (!r.containsKey(key)) continue;
            Object raw = r.get(key);
            try {
                switch (spec.type) {
                    case BOOL: {
                        boolean v = raw instanceof Boolean ? (Boolean) raw
                                : Boolean.parseBoolean(String.valueOf(raw));
                        boolean cur;
                        try {
                            cur = prefs.getBoolean(key, !v);
                        } catch (ClassCastException cce) {
                            cur = !v; // stored with another type: overwrite
                        }
                        if (cur != v) ed.putBoolean(key, v);
                        break;
                    }
                    case INT: {
                        int v = raw instanceof Number ? ((Number) raw).intValue()
                                : Integer.parseInt(String.valueOf(raw).trim());
                        v = Math.max(spec.min, Math.min(spec.max, v));
                        if (spec.intAsString) ed.putString(key, String.valueOf(v));
                        else ed.putInt(key, v);
                        break;
                    }
                    case STRING: {
                        String v = raw == null ? "" : String.valueOf(raw).trim();
                        if (spec.choices != null && !spec.choices.contains(v)) {
                            Log.w(TAG, "Ignoring invalid value for " + key + ": " + v);
                            continue;
                        }
                        // An empty username in the policy means "not managed".
                        if (Prefs.USERNAME.equals(key) && v.isEmpty()) continue;
                        if (!v.equals(Prefs.string(context, key, null))) ed.putString(key, v);
                        break;
                    }
                }
                managedNow.add(key);
            } catch (RuntimeException ex) {
                Log.w(TAG, "Ignoring invalid value for " + key, ex);
            }
        }
        ed.apply();
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putStringSet(PREF_MANAGED_KEYS, managedNow).apply();
    }

    /**
     * Names/paths separated by ';', new lines, '|' or ','. A JSON-style list
     * (["Local","Radio"]) also works, since consoles sometimes send one.
     */
    public static List<String> splitChannels(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        s = s.trim();
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        for (String part : s.split("[;\\n\\r|,]+")) {
            String t = part.replace('\u00A0', ' ').trim();
            if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) t = t.substring(1, t.length() - 1).trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }
}
