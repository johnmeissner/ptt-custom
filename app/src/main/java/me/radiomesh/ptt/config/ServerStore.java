/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.config;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import me.radiomesh.mesh.ServerConfig;
import me.radiomesh.ptt.managed.ManagedConfig;

/**
 * Coordination servers: the MDM policy's (read live, never edited locally), then the user's own
 * (unless the policy sets allow_user_servers = false). Servers learned from the federation are
 * kept separately as fallbacks.
 */
public final class ServerStore {
    private static final String TAG = "ServerStore";
    private static final String PREFS = "coord_servers";
    private static final String KEY_LIST = "user_servers";
    private static final String KEY_LEARNED = "learned_servers";
    private static final String KEY_NEXT_ID = "next_id";

    private ServerStore() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static List<ServerEntry> all(Context c) {
        List<ServerEntry> out = new ArrayList<>(ManagedConfig.readServers(c));
        if (ManagedConfig.allowUserServers(c)) out.addAll(userServers(c));
        return out;
    }

    public static List<ServerEntry> userServers(Context c) {
        List<ServerEntry> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(c).getString(KEY_LIST, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                ServerEntry s = new ServerEntry();
                s.id = o.getLong("id");
                s.url = o.optString("url", "");
                s.name = o.optString("name", "");
                s.token = o.optString("token", "");
                s.pin = o.optString("pin", "");
                out.add(s);
            }
        } catch (JSONException e) {
            Log.w(TAG, "Corrupt server list", e);
        }
        return out;
    }

    private static void write(Context c, List<ServerEntry> list) {
        JSONArray arr = new JSONArray();
        try {
            for (ServerEntry s : list) {
                arr.put(new JSONObject().put("id", s.id).put("url", s.url).put("name", s.name)
                        .put("token", s.token).put("pin", s.pin));
            }
        } catch (JSONException e) {
            Log.w(TAG, e);
        }
        prefs(c).edit().putString(KEY_LIST, arr.toString()).apply();
    }

    /** Adds (id <= 0) or updates a user server. */
    public static void save(Context c, ServerEntry s) {
        List<ServerEntry> list = userServers(c);
        s.url = ServerConfig.normalize(s.url);
        if (s.id <= 0) {
            long next = prefs(c).getLong(KEY_NEXT_ID, 1);
            s.id = next;
            prefs(c).edit().putLong(KEY_NEXT_ID, next + 1).apply();
            list.add(s);
        } else {
            for (int i = 0; i < list.size(); i++) if (list.get(i).id == s.id) list.set(i, s);
        }
        write(c, list);
    }

    public static void delete(Context c, long id) {
        List<ServerEntry> keep = new ArrayList<>();
        for (ServerEntry s : userServers(c)) if (s.id != id) keep.add(s);
        write(c, keep);
    }

    public static List<String> learned(Context c) {
        return new ArrayList<>(prefs(c).getStringSet(KEY_LEARNED, new LinkedHashSet<>()));
    }

    public static void addLearned(Context c, List<String> urls) {
        Set<String> s = new LinkedHashSet<>(prefs(c).getStringSet(KEY_LEARNED, new LinkedHashSet<>()));
        if (s.addAll(urls)) prefs(c).edit().putStringSet(KEY_LEARNED, s).apply();
    }

    public static void clearLearned(Context c) {
        prefs(c).edit().remove(KEY_LEARNED).apply();
    }
}
