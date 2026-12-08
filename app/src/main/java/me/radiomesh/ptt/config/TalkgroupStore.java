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
import java.util.List;

import me.radiomesh.ptt.managed.ManagedConfig;

/**
 * Talkgroups: the MDM policy's (read live), then the user's own (unless the policy sets
 * allow_user_talkgroups = false). Keys are stored in the app's private storage.
 */
public final class TalkgroupStore {
    private static final String TAG = "TalkgroupStore";
    private static final String PREFS = "talkgroups";
    private static final String KEY_LIST = "user_talkgroups";
    private static final String KEY_NEXT_ID = "next_id";

    private TalkgroupStore() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static List<TalkgroupEntry> all(Context c) {
        List<TalkgroupEntry> out = new ArrayList<>(ManagedConfig.readTalkgroups(c));
        if (ManagedConfig.allowUserTalkgroups(c)) out.addAll(userTalkgroups(c));
        return out;
    }

    public static List<TalkgroupEntry> userTalkgroups(Context c) {
        List<TalkgroupEntry> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs(c).getString(KEY_LIST, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                TalkgroupEntry t = new TalkgroupEntry();
                t.id = o.getLong("id");
                t.name = o.optString("name", "");
                t.key = o.optString("key", "");
                t.isDefault = o.optBoolean("default", false);
                out.add(t);
            }
        } catch (JSONException e) {
            Log.w(TAG, "Corrupt talkgroup list", e);
        }
        return out;
    }

    private static void write(Context c, List<TalkgroupEntry> list) {
        JSONArray arr = new JSONArray();
        try {
            for (TalkgroupEntry t : list) {
                arr.put(new JSONObject().put("id", t.id).put("name", t.name).put("key", t.key)
                        .put("default", t.isDefault));
            }
        } catch (JSONException e) {
            Log.w(TAG, e);
        }
        prefs(c).edit().putString(KEY_LIST, arr.toString()).apply();
    }

    public static void save(Context c, TalkgroupEntry t) {
        List<TalkgroupEntry> list = userTalkgroups(c);
        if (t.id <= 0) {
            long next = prefs(c).getLong(KEY_NEXT_ID, 1);
            t.id = next;
            prefs(c).edit().putLong(KEY_NEXT_ID, next + 1).apply();
            list.add(t);
        } else {
            for (int i = 0; i < list.size(); i++) if (list.get(i).id == t.id) list.set(i, t);
        }
        write(c, list);
    }

    public static void delete(Context c, long id) {
        List<TalkgroupEntry> keep = new ArrayList<>();
        for (TalkgroupEntry t : userTalkgroups(c)) if (t.id != id) keep.add(t);
        write(c, keep);
    }

    /** Moves a user talkgroup up (-1) or down (+1). */
    public static void move(Context c, long id, int dir) {
        List<TalkgroupEntry> list = userTalkgroups(c);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id == id) {
                int j = i + dir;
                if (j < 0 || j >= list.size()) return;
                TalkgroupEntry x = list.get(i);
                list.set(i, list.get(j));
                list.set(j, x);
                write(c, list);
                return;
            }
        }
    }
}
