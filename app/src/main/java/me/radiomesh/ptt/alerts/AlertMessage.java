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
 * <p>A radio gateway adds {@code "kind":"radio_tx","status":"queued|sent|failed"} to tell the talker what became of
 * a transmission on the radio: queued and sent are quiet status lines, failed a notice.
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
    /** "radio_tx" for a radio gateway's delivery notice, else null. */
    public final String kind;
    /** For radio_tx: queued, sent or failed. */
    public final String status;

    public static final String KIND_RADIO_TX = "radio_tx";

    public AlertMessage(Level level, String text, String from, String id) {
        this(level, text, from, id, null, null);
    }

    public AlertMessage(Level level, String text, String from, String id, String kind, String status) {
        this.level = level;
        this.text = text;
        this.from = from;
        this.id = id;
        this.kind = kind;
        this.status = status;
    }

    /** A radio gateway's quiet status line (queued, sent after waiting): no chime, no notification. */
    public boolean isQuietRadioStatus() {
        return KIND_RADIO_TX.equals(kind) && !"failed".equals(status);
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
                    from, o.optString("id", null), o.optString("kind", null), o.optString("status", null));
        } catch (JSONException e) {
            return new AlertMessage(Level.TEXT, s.trim(), from, null);
        }
    }
}
