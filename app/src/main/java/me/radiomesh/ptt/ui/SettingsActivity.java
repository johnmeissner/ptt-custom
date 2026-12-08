/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceGroup;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import me.radiomesh.ptt.BootReceiver;
import me.radiomesh.ptt.BuildConfig;
import me.radiomesh.ptt.Prefs;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.bluetooth.BlePttClient;
import me.radiomesh.ptt.bluetooth.BlePttLearnDialog;
import me.radiomesh.ptt.managed.ManagedConfig;
import me.radiomesh.ptt.service.PttService;

public class SettingsActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        Insets.apply(findViewById(R.id.root));
        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        toolbar.setNavigationOnClickListener(v -> finish());
        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.settingsContainer, new SettingsFragment())
                    .commit();
        }
    }

    public static class SettingsFragment extends PreferenceFragmentCompat {
        @Override
        public void onResume() {
            super.onResume();
            updateSummaries();
        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            ManagedConfig.syncSettings(requireContext());
            setPreferencesFromResource(R.xml.preferences, rootKey);

            find("talk_key_pick").setOnPreferenceClickListener(p -> {
                pickTalkKey();
                return true;
            });
            find("ble_learn").setOnPreferenceClickListener(p -> {
                ActivityCompat.requestPermissions(requireActivity(), BlePttClient.requiredPermissions(), 2);
                BlePttLearnDialog.show(requireContext(), this::updateSummaries);
                return true;
            });
            find("ble_forget").setOnPreferenceClickListener(p -> {
                Prefs.get(requireContext()).edit()
                        .remove(Prefs.BLE_CHAR).remove(Prefs.BLE_PRESS).remove(Prefs.BLE_RELEASE)
                        .remove(Prefs.BLE_ADDRESS).apply();
                Toast.makeText(requireContext(), R.string.bleForgotten, Toast.LENGTH_SHORT).show();
                updateSummaries();
                return true;
            });
            find("mesh_key_pick").setOnPreferenceClickListener(p -> {
                MeshKeyDialog.show(requireActivity(), this::applyMeshChange);
                return true;
            });
            find("talkgroups_pick").setOnPreferenceClickListener(p -> {
                TalkgroupsDialog.show(requireActivity(), this::applyMeshChange);
                return true;
            });
            find("servers_pick").setOnPreferenceClickListener(p -> {
                ServersDialog.show(requireActivity(), this::applyMeshChange);
                return true;
            });
            find("battery_opt").setOnPreferenceClickListener(p -> {
                requestBatteryExemption();
                return true;
            });
            find("diagnostics").setOnPreferenceClickListener(p -> {
                PttService s = PttService.running();
                String text = s == null ? getString(R.string.stateOffline)
                        : getString(R.string.diagText, s.getNodeId(), s.getNetworkId(), s.describeLinks());
                new MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.diagnostics)
                        .setMessage(text)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
                return true;
            });
            find(Prefs.START_ON_BOOT).setOnPreferenceChangeListener((p, v) -> {
                if (Boolean.TRUE.equals(v) && !BootReceiver.canStartFromBackground(requireContext())) {
                    new MaterialAlertDialogBuilder(requireContext())
                            .setTitle(R.string.overlayTitle)
                            .setMessage(R.string.overlayMessage)
                            .setPositiveButton(R.string.overlayGrant, (d, w) -> {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:" + requireContext().getPackageName())));
                                }
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                }
                return true;
            });
            find(Prefs.BLE_ENABLED).setOnPreferenceChangeListener((p, v) -> {
                if (Boolean.TRUE.equals(v)) {
                    ActivityCompat.requestPermissions(requireActivity(), BlePttClient.requiredPermissions(), 2);
                }
                return true;
            });
            find("about").setSummary(getString(R.string.aboutSummary, BuildConfig.VERSION_NAME,
                    BuildConfig.APPLICATION_ID));
            applyLocks(getPreferenceScreen());
            updateSummaries();
        }

        private void applyMeshChange() {
            PttService s = PttService.running();
            if (s != null) s.reloadConfig();
            updateSummaries();
        }

        @android.annotation.SuppressLint("BatteryLife") // a PTT radio must receive while the screen is off
        private void requestBatteryExemption() {
            android.os.PowerManager pm = requireContext().getSystemService(android.os.PowerManager.class);
            if (pm != null && pm.isIgnoringBatteryOptimizations(requireContext().getPackageName())) {
                Toast.makeText(requireContext(), R.string.batteryAlready, Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + requireContext().getPackageName())));
            } catch (RuntimeException e) {
                startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            }
        }

        private Preference find(String key) {
            Preference p = findPreference(key);
            if (p == null) throw new IllegalStateException("missing preference " + key);
            return p;
        }

        private void applyLocks(PreferenceGroup group) {
            for (int i = 0; i < group.getPreferenceCount(); i++) {
                Preference p = group.getPreference(i);
                if (p instanceof PreferenceGroup) {
                    applyLocks((PreferenceGroup) p);
                    continue;
                }
                if (p.getKey() != null && ManagedConfig.isLocked(requireContext(), p.getKey())) {
                    p.setEnabled(false);
                    if (p.getSummaryProvider() == null) p.setSummary(R.string.managedByOrg);
                }
            }
            if (ManagedConfig.isLocked(requireContext(), Prefs.TALK_KEY)) {
                find("talk_key_pick").setEnabled(false);
            }
        }

        private void updateSummaries() {
            if (!isAdded()) return;
            android.content.Context c = requireContext();
            find("mesh_key_pick").setSummary(me.radiomesh.ptt.config.MeshSettings.meshKeyText(c) == null
                    ? getString(R.string.meshKeyNotSet)
                    : getString(me.radiomesh.ptt.config.MeshSettings.meshKeyManaged(c) ? R.string.managedByOrg : R.string.meshKeySet));
            find("talkgroups_pick").setSummary(getResources().getQuantityString(R.plurals.talkgroupCount,
                    me.radiomesh.ptt.config.TalkgroupStore.all(c).size(), me.radiomesh.ptt.config.TalkgroupStore.all(c).size()));
            int servers = me.radiomesh.ptt.config.ServerStore.all(c).size();
            find("servers_pick").setSummary(servers == 0 ? getString(R.string.serversNoneLan)
                    : getResources().getQuantityString(R.plurals.serverCount, servers, servers));
            android.os.PowerManager pm = c.getSystemService(android.os.PowerManager.class);
            find("battery_opt").setSummary(pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName())
                    ? R.string.batteryAlready : R.string.batterySum);
            int key = Prefs.integer(requireContext(), Prefs.TALK_KEY, -1);
            find("talk_key_pick").setSummary(key > 0 ? KeyEvent.keyCodeToString(key)
                    : getString(R.string.talkKeyNone));
            String ch = Prefs.string(requireContext(), Prefs.BLE_CHAR, "");
            String rel = Prefs.string(requireContext(), Prefs.BLE_RELEASE, "");
            find("ble_learn").setSummary(ch == null || ch.isEmpty() ? getString(R.string.bleLearnSumNone)
                    : getString(rel == null || rel.isEmpty() ? R.string.bleLearnSumToggle : R.string.bleLearnSumHold));
        }

        private void pickTalkKey() {
            AlertDialog d = new MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.talkKey)
                    .setMessage(R.string.talkKeyPress)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setNeutralButton(R.string.talkKeyClear, (dialog, w) -> {
                        Prefs.get(requireContext()).edit().putInt(Prefs.TALK_KEY, -1).apply();
                        updateSummaries();
                    })
                    .create();
            d.setOnKeyListener((dialog, keyCode, event) -> {
                if (keyCode == KeyEvent.KEYCODE_BACK) return false;
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    Prefs.get(requireContext()).edit().putInt(Prefs.TALK_KEY, keyCode).apply();
                    updateSummaries();
                    dialog.dismiss();
                }
                return true;
            });
            d.show();
        }
    }
}
