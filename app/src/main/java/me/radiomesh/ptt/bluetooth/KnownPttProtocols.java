/*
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

package me.radiomesh.ptt.bluetooth;

import android.bluetooth.BluetoothHeadset;
import android.content.Intent;
import android.os.Bundle;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/**
 * Built-in decoders for the PTT protocols used by "Zello-compatible" Bluetooth mics/buttons, so
 * they work without the learn step.
 *
 * Protocol facts as documented by open-source implementations (no code copied):
 * <ul>
 *   <li>Inrico B02/BT02 BLE: characteristic 894c8042-e841-461c-a5c9-5a73d25db08e,
 *       0x01 = PTT down, 0x00 = up (0x03 top key, 0x08 SOS are ignored).
 *       (chepil/InricoB02PTTIOS, TX-TAK/TAK-XVoice)</li>
 *   <li>HM-10 / TI CC254x style buttons (Focket PTT-Z01, Pryme BT-PTT-Z, …): characteristic
 *       0xFFE1, 0x01 = down, 0x00 = up. (dannymcc/android-ble-ptt)</li>
 *   <li>Inrico mics over classic SPP (or a BLE UART path): ASCII "+PTT=P" / "+PTT=R".
 *       (chepil/HyTalkPTT)</li>
 *   <li>Inrico mics over HFP: vendor AT event +XEVENT=TALK,1 / TALK,0, company id 85.
 *       (chepil/HyTalkPTT)</li>
 *   <li>BTECH BS-22: Qualcomm/CSR GAIA notification characteristic
 *       00001102-d102-11e1-9b23-00025b00a5a5, 10 0a 01 01 10 10 = down,
 *       10 0a 01 01 10 11 = up (captured with the learn dialog on a real BS-22).</li>
 * </ul>
 */
public final class KnownPttProtocols {
    public static final UUID INRICO_BLE_CHAR = UUID.fromString("894c8042-e841-461c-a5c9-5a73d25db08e");
    public static final UUID HM10_CHAR = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    public static final UUID GAIA_NOTIFY_CHAR = UUID.fromString("00001102-d102-11e1-9b23-00025b00a5a5");
    private static final byte[] BS22_PTT_DOWN = {0x10, 0x0a, 0x01, 0x01, 0x10, 0x10};
    private static final byte[] BS22_PTT_UP = {0x10, 0x0a, 0x01, 0x01, 0x10, 0x11};

    public static final String ASCII_PRESS = "+PTT=P";
    public static final String ASCII_RELEASE = "+PTT=R";

    /** HFP vendor-specific event company id used by Inrico's +XEVENT (Plantronics' id). */
    public static final int XEVENT_COMPANY_ID = 85;

    private KnownPttProtocols() {
    }

    /**
     * @return TRUE = PTT down, FALSE = PTT up, null = not a known PTT frame.
     */
    public static Boolean decodeBle(UUID characteristic, byte[] value) {
        if (value == null || value.length == 0) {
            return null;
        }
        Boolean ascii = decodeAscii(new String(value, StandardCharsets.US_ASCII));
        if (ascii != null) {
            return ascii;
        }
        if (GAIA_NOTIFY_CHAR.equals(characteristic)) {
            if (java.util.Arrays.equals(value, BS22_PTT_DOWN)) return Boolean.TRUE;
            if (java.util.Arrays.equals(value, BS22_PTT_UP)) return Boolean.FALSE;
            return null; // other GAIA traffic (other keys, status)
        }
        if (INRICO_BLE_CHAR.equals(characteristic) || HM10_CHAR.equals(characteristic)) {
            int v = value[0] & 0xff;
            if (v == 0x01) return Boolean.TRUE;
            if (v == 0x00) return Boolean.FALSE;
        }
        return null;
    }

    /** Last "+PTT=P"/"+PTT=R" in the text, or null. */
    public static Boolean decodeAscii(String s) {
        if (s == null) return null;
        int p = s.lastIndexOf(ASCII_PRESS);
        int r = s.lastIndexOf(ASCII_RELEASE);
        if (p < 0 && r < 0) return null;
        return p > r;
    }

    public static String xeventCategory() {
        return BluetoothHeadset.VENDOR_SPECIFIC_HEADSET_EVENT_COMPANY_ID_CATEGORY + "." + XEVENT_COMPANY_ID;
    }

    /** Decodes an ACTION_VENDOR_SPECIFIC_HEADSET_EVENT carrying TALK,1 / TALK,0. */
    public static Boolean decodeVendorHeadsetEvent(Intent intent) {
        if (intent == null) return null;
        Bundle extras = intent.getExtras();
        if (extras == null) return null;
        Object rawArgs = extras.get(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS);
        if (rawArgs instanceof Object[]) {
            Object[] args = (Object[]) rawArgs;
            if (args.length >= 2 && args[0] instanceof String
                    && "TALK".equalsIgnoreCase(((String) args[0]).trim())
                    && args[1] instanceof Number) {
                long v = ((Number) args[1]).longValue();
                if (v == 1) return Boolean.TRUE;
                if (v == 0) return Boolean.FALSE;
            }
            for (Object o : args) {
                Boolean b = decodeTalkText(o == null ? null : o.toString());
                if (b != null) return b;
            }
        }
        return decodeTalkText(extras.getString(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD));
    }

    private static Boolean decodeTalkText(String s) {
        if (s == null) return null;
        String u = s.toUpperCase(Locale.ROOT).replace(" ", "");
        if (u.contains("TALK,1")) return Boolean.TRUE;
        if (u.contains("TALK,0")) return Boolean.FALSE;
        return null;
    }
}
