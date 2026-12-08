/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.alerts;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * A message's content inside the mesh's encrypted envelope:
 * <pre>{"v":1,"level":"alarm|notice|text","text":"...","id":"3fa9c2d1"}</pre>
 * The sender is authenticated by the envelope's signature, so it isn't repeated here.
 */
public final class AlertMessage {
    public enum Level {
        /** Looping alarm until acknowledged (or the configured time runs out). */
        ALARM,
        /** One chime and a notification. */
        NOTICE,
        /** Any other text message: shown in the history, no sound. */
        TEXT;

        public static Level parse(String s, Level def) {
            if (s == null) return def;
            switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "alarm":
                case "alert":
                case "emergency":
                    return ALARM;
                case "notice":
                case "notify":
                case "chime":
                    return NOTICE;
                case "text":
                case "message":
                case "silent":
                    return TEXT;
                default:
                    return def;
            }
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    public final Level level;
    public final String text;
    /** Display name of the sender (filled in by the receiver from the mesh). */
    public final String from;
    public final String id;

    public AlertMessage(Level level, String text, String from, String id) {
        this.level = level;
        this.text = text;
        this.from = from;
        this.id = id;
    }

    public static String newId() {
        return String.format(Locale.ROOT, "%08x", RANDOM.nextInt());
    }

    public static byte[] encode(Level level, String text, String id) {
        try {
            return new JSONObject().put("v", 1).put("level", level.name().toLowerCase(Locale.ROOT))
                    .put("text", text == null ? "" : text.trim()).put("id", id).toString()
                    .getBytes(StandardCharsets.UTF_8);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Never returns null; unknown content becomes a plain text message. */
    public static AlertMessage decode(byte[] payload, String from) {
        String s = new String(payload, StandardCharsets.UTF_8);
        try {
            JSONObject o = new JSONObject(s);
            return new AlertMessage(Level.parse(o.optString("level"), Level.TEXT), o.optString("text", "").trim(),
                    from, o.optString("id", null));
        } catch (JSONException e) {
            return new AlertMessage(Level.TEXT, s.trim(), from, null);
        }
    }
}
