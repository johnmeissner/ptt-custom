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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Case-insensitive substring match against a ";" or "," separated list of device names. */
final class DeviceNameMatcher {
    private final List<String> mNames = new ArrayList<>();

    DeviceNameMatcher(String names) {
        if (names != null) {
            for (String n : names.split("[;,]")) {
                String t = n.trim().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) mNames.add(t);
            }
        }
    }

    boolean isEmpty() {
        return mNames.isEmpty();
    }

    boolean matches(String deviceName) {
        if (deviceName == null) return false;
        String d = deviceName.toLowerCase(Locale.ROOT);
        for (String n : mNames) {
            if (d.contains(n)) return true;
        }
        return false;
    }

    @Override
    public String toString() {
        return android.text.TextUtils.join(", ", mNames);
    }
}
