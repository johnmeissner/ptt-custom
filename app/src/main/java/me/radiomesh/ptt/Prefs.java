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

package me.radiomesh.ptt;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import androidx.preference.PreferenceManager;

import java.util.Locale;
import java.util.Random;

/**
 * App settings. Every key is also an MDM managed-configuration key (see
 * res/xml/app_restrictions.xml and {@link me.radiomesh.ptt.managed.ManagedConfig}).
 */
public final class Prefs {
    // General
    public static final String USERNAME = "defaultUsername";
    /** Turn the radio on when the app starts. */
    public static final String AUTO_CONNECT_LAST = "auto_connect_last";
    public static final String KEEP_SCREEN_ON = "stay_awake";
    public static final String START_ON_BOOT = "start_on_boot";
    // Mesh
    /** The mesh key (passphrase or 32-byte key): phones with the same key form one mesh. */
    public static final String MESH_KEY = "mesh_key";
    /** Find phones on the same network without a server (UDP broadcast). */
    public static final String LAN_DISCOVERY = "lan_discovery";
    /** Relay for phones that can't reach a server (and between LAN segments). */
    public static final String RELAY = "mesh_relay";
    /** Try a direct, hole-punched path for private calls. */
    public static final String DIRECT_PRIVATE = "direct_private_calls";
    /** Also use servers learned from the federation. */
    public static final String USE_LEARNED_SERVERS = "use_learned_servers";
    /** Fixed peer addresses (host:port, separated by ; or new lines), e.g. other sites over a VPN. */
    public static final String MESH_PEERS = "mesh_peers";
    public static final String UDP_PORT = "mesh_udp_port";
    /** Hours old prekeys are kept (bounds how long stored messages stay readable; shorter = stronger forward secrecy). */
    public static final String PREKEY_RETENTION = "prekey_retention_hours";
    /** Hear every talkgroup, not just the selected one (uses more data and battery). */
    public static final String SCAN_ALL = "scan_all_talkgroups";
    /** Seconds after the last private-call audio before PTT goes back to the talkgroup. */
    public static final String PRIVATE_HANG = "private_call_hang";
    // PTT
    public static final String PTT_TOGGLE = "togglePtt";
    public static final String TALK_KEY = "talkKey";
    public static final String TX_TONES = "tx_tones";
    public static final String RX_TONES = "rx_tones";
    public static final String VIBRATE = "ptt_vibrate";
    public static final String TX_TIMEOUT = "tx_timeout";
    // Alerts
    public static final String ALERT_ENABLED = "alert_enabled";
    public static final String ALERT_SOUND = "alert_sound";
    public static final String ALERT_VIBRATE = "alert_vibrate";
    public static final String ALERT_DURATION = "alert_duration";
    /** Show the Alerts tab (preset and custom messages, message history). */
    public static final String ALERTS_TAB = "alerts_tab";
    public static final String ALERT_FREE_TEXT = "alert_free_text";
    /** Level for custom messages: choose (user picks), alarm, notice or text. */
    public static final String ALERT_FREE_TEXT_LEVEL = "alert_free_text_level";
    /** Key whose long press sends an emergency alarm (default Samsung Top key 1079; -1 = none). */
    public static final String EMERGENCY_KEY = "emergency_key";
    public static final int EMERGENCY_KEY_DEFAULT = 1079;
    /** Seconds the emergency key must be held; 0 = off. */
    public static final String EMERGENCY_HOLD = "emergency_key_hold";
    public static final int EMERGENCY_HOLD_DEFAULT = 2;
    /** Emergency key message; empty = the built-in emergency text. */
    public static final String EMERGENCY_TEXT = "emergency_key_text";
    /** "current" (talkgroup you're on) or "all" (every channel). */
    public static final String EMERGENCY_TARGET = "emergency_key_target";
    // Audio
    public static final String HALF_DUPLEX = "half_duplex";
    public static final String INPUT_BITRATE = "input_bitrate";
    public static final String FRAMES_PER_PACKET = "audio_per_packet";
    public static final String PREPROCESSOR = "preprocessor_enabled";
    public static final String INPUT_VOLUME = "inputVolume";
    public static final String OUTPUT_VOLUME = "outputVolume";
    // Bluetooth (same keys as the Radio/Mumla fork, so existing MDM policies carry over)
    public static final String BT_AUTO_SCO = "bt_auto_sco";
    public static final String BT_SCO_ON_DEMAND = "bt_sco_on_demand";
    public static final String BT_MEDIA_BUTTON_PTT = "bt_media_button_ptt";
    public static final String BT_MEDIA_BUTTON_MODE = "bt_media_button_mode";
    public static final String BLE_ENABLED = "ble_ptt_enabled";
    public static final String BLE_NAME = "ble_ptt_device_name";
    public static final String BLE_ADDRESS = "ble_ptt_address";
    public static final String BLE_CHAR = "ble_ptt_characteristic";
    public static final String BLE_PRESS = "ble_ptt_press_value";
    public static final String BLE_RELEASE = "ble_ptt_release_value";

    // Internal state (not managed)
    public static final String NAME_CONFIRMED = "name_confirmed";
    public static final String CURRENT_TALKGROUP = "current_talkgroup_tag";
    public static final String RADIO_ON = "radio_on";

    public static final String DEFAULT_BLE_NAME = "BS-22;B01;B02PTT;PTT-";

    private Prefs() {
    }

    public static SharedPreferences get(Context c) {
        return PreferenceManager.getDefaultSharedPreferences(c);
    }

    public static String username(Context c) {
        SharedPreferences p = get(c);
        String name = p.getString(USERNAME, "");
        if (TextUtils.isEmpty(name)) {
            name = String.format(Locale.ROOT, "Radio-%04d", new Random().nextInt(10000));
            p.edit().putString(USERNAME, name).apply();
        }
        return name.trim();
    }

    public static boolean bool(Context c, String key, boolean def) {
        return get(c).getBoolean(key, def);
    }

    /** Integers may be stored as int (MDM) or string (EditTextPreference). */
    public static int integer(Context c, String key, int def) {
        SharedPreferences p = get(c);
        try {
            return p.getInt(key, def);
        } catch (ClassCastException e) {
            try {
                return Integer.parseInt(p.getString(key, String.valueOf(def)).trim());
            } catch (RuntimeException e2) {
                return def;
            }
        }
    }

    public static String string(Context c, String key, String def) {
        try {
            return get(c).getString(key, def);
        } catch (ClassCastException e) {
            return def;
        }
    }

}
