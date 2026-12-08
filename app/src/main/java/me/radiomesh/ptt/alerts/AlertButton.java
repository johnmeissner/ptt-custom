/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.alerts;

import android.content.Context;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.managed.ManagedConfig;

/**
 * A preset message button on the Alerts tab. Comes from MDM {@code alert_buttons} when set;
 * otherwise from the user's own edited list, or the built-in defaults.
 */
public final class AlertButton {
    public static final String KEY_BUTTONS = "alert_buttons";
    /** Target meaning "the talkgroup you're on". */
    public static final String TARGET_CURRENT = "";
    /** Target meaning "every channel on the server" (root channel tree). */
    public static final String TARGET_ALL = "all";
    /** The user's own button list (JSON), used when MDM doesn't set {@link #KEY_BUTTONS}. */
    private static final String KEY_USER_BUTTONS = "user_alert_buttons";

    public final String label;
    public final String text;
    public final AlertMessage.Level level;
    public final String target;
    public final boolean confirm;

    public AlertButton(String label, String text, AlertMessage.Level level, String target, boolean confirm) {
        this.label = label;
        this.text = text;
        this.level = level;
        this.target = target == null ? TARGET_CURRENT : target.trim();
        this.confirm = confirm;
    }

    /** True when MDM sets the buttons, so the user can't edit them. */
    public static boolean isManaged(Context c) {
        return ManagedConfig.restrictions(c).containsKey(KEY_BUTTONS);
    }

    public static List<AlertButton> load(Context c) {
        List<AlertButton> out = new ArrayList<>();
        Parcelable[] entries = ManagedConfig.restrictions(c).getParcelableArray(KEY_BUTTONS);
        if (entries != null) {
            for (Parcelable p : entries) {
                if (!(p instanceof Bundle)) continue;
                Bundle b = (Bundle) p;
                String text = trim(b.getString("text"));
                String label = trim(b.getString("label"));
                if (TextUtils.isEmpty(text)) text = label;
                if (TextUtils.isEmpty(text)) continue;
                if (TextUtils.isEmpty(label)) label = text;
                AlertMessage.Level level = AlertMessage.Level.parse(b.getString("level"), AlertMessage.Level.NOTICE);
                boolean confirm = b.containsKey("confirm") ? b.getBoolean("confirm")
                        : level == AlertMessage.Level.ALARM;
                out.add(new AlertButton(label, text, level, b.getString("target"), confirm));
            }
            return out; // an MDM-provided (even empty) list replaces the defaults
        }
        List<AlertButton> user = loadUser(c);
        if (user != null) return user;
        return defaults(c);
    }

    public static List<AlertButton> defaults(Context c) {
        List<AlertButton> out = new ArrayList<>();
        out.add(new AlertButton(c.getString(R.string.alertDefEmergency), c.getString(R.string.alertDefEmergencyText),
                AlertMessage.Level.ALARM, TARGET_CURRENT, true));
        out.add(new AlertButton(c.getString(R.string.alertDefBackup), c.getString(R.string.alertDefBackupText),
                AlertMessage.Level.ALARM, TARGET_CURRENT, true));
        out.add(new AlertButton(c.getString(R.string.alertDefReturn), c.getString(R.string.alertDefReturnText),
                AlertMessage.Level.NOTICE, TARGET_CURRENT, false));
        out.add(new AlertButton(c.getString(R.string.alertDefClear), c.getString(R.string.alertDefClearText),
                AlertMessage.Level.NOTICE, TARGET_CURRENT, false));
        return out;
    }

    private static List<AlertButton> loadUser(Context c) {
        String json = Prefs.string(c, KEY_USER_BUTTONS, null);
        if (TextUtils.isEmpty(json)) return null;
        try {
            JSONArray a = new JSONArray(json);
            List<AlertButton> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String text = o.optString("text", "").trim();
                if (text.isEmpty()) continue;
                String label = o.optString("label", "").trim();
                AlertMessage.Level level = AlertMessage.Level.parse(o.optString("level"), AlertMessage.Level.NOTICE);
                out.add(new AlertButton(label.isEmpty() ? text : label, text, level,
                        o.optString("target", TARGET_CURRENT), o.optBoolean("confirm", level == AlertMessage.Level.ALARM)));
            }
            return out;
        } catch (JSONException e) {
            return null;
        }
    }

    /** Saves the user's own button list (an empty list hides the buttons). */
    public static void saveUser(Context c, List<AlertButton> buttons) {
        JSONArray a = new JSONArray();
        try {
            for (AlertButton b : buttons) {
                a.put(new JSONObject().put("label", b.label).put("text", b.text)
                        .put("level", b.level.name().toLowerCase(java.util.Locale.ROOT))
                        .put("target", b.target).put("confirm", b.confirm));
            }
        } catch (JSONException ignored) {
        }
        Prefs.get(c).edit().putString(KEY_USER_BUTTONS, a.toString()).apply();
    }

    /** Back to the built-in buttons. */
    public static void resetUser(Context c) {
        Prefs.get(c).edit().remove(KEY_USER_BUTTONS).apply();
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }
}
