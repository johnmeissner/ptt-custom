/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;

import androidx.appcompat.app.AlertDialog;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import me.radiomesh.ptt.R;
import me.radiomesh.ptt.config.ServerEntry;
import me.radiomesh.ptt.config.ServerStore;
import me.radiomesh.ptt.managed.ManagedConfig;

/**
 * Coordination servers. The app connects to the nearest one that answers (lowest latency) and
 * fails over to the others; servers learned from the federation are listed as fallbacks.
 */
final class ServersDialog {
    private ServersDialog() {
    }

    static void show(Activity a, Runnable onChanged) {
        List<ServerEntry> servers = ServerStore.all(a);
        List<String> learned = ServerStore.learned(a);
        boolean canAdd = ManagedConfig.allowUserServers(a);
        List<String> labels = new ArrayList<>();
        for (ServerEntry s : servers) labels.add((s.managed ? "🔒 " : "") + s.displayName() + "\n" + s.url);
        for (String u : learned) labels.add(a.getString(R.string.serverLearned) + "\n" + u);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(a, R.layout.item_server, R.id.serverText, labels);
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(a)
                .setTitle(R.string.serversTitle)
                .setNegativeButton(R.string.close, null);
        if (labels.isEmpty()) {
            b.setMessage(canAdd ? R.string.serversEmpty : R.string.serversEmptyManaged);
        } else {
            b.setAdapter(adapter, (d, which) -> {
                if (which >= servers.size()) {
                    new MaterialAlertDialogBuilder(a)
                            .setTitle(R.string.serverLearned)
                            .setMessage(R.string.serverLearnedHelp)
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton(R.string.serverForgetLearned, (d2, w) -> {
                                ServerStore.clearLearned(a);
                                onChanged.run();
                            })
                            .show();
                    return;
                }
                ServerEntry s = servers.get(which);
                CharSequence[] items = s.managed ? new CharSequence[]{a.getString(R.string.serverTest)}
                        : new CharSequence[]{a.getString(R.string.serverTest), a.getString(R.string.serverEdit),
                        a.getString(R.string.serverDelete)};
                new MaterialAlertDialogBuilder(a)
                        .setTitle(s.displayName())
                        .setItems(items, (d2, w) -> {
                            if (w == 0) {
                                test(a, s);
                            } else if (w == 1) {
                                edit(a, s, onChanged);
                            } else {
                                ServerStore.delete(a, s.id);
                                onChanged.run();
                            }
                        })
                        .show();
            });
        }
        if (canAdd) b.setPositiveButton(R.string.serverAdd, (d, w) -> edit(a, null, onChanged));
        b.show();
    }

    /** Runs the step-by-step connection check (DNS, TCP, TLS, HTTP, WebSocket) and shows it. */
    static void test(Activity a, ServerEntry s) {
        AlertDialog d = new MaterialAlertDialogBuilder(a)
                .setTitle(a.getString(R.string.serverTesting, s.displayName()))
                .setMessage(R.string.serverTestingWait)
                .setPositiveButton(android.R.string.ok, null)
                .show();
        new Thread(() -> {
            String result = me.radiomesh.mesh.MeshNode.diagnose(s.toConfig());
            a.runOnUiThread(() -> {
                if (d.isShowing()) d.setMessage(result);
            });
        }, "ServerTest").start();
    }

    static void edit(Activity a, ServerEntry existing, Runnable onChanged) {
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_server, null);
        EditText url = v.findViewById(R.id.serverUrl);
        EditText name = v.findViewById(R.id.serverName);
        EditText token = v.findViewById(R.id.serverToken);
        EditText pin = v.findViewById(R.id.serverPin);
        if (existing != null) {
            url.setText(existing.url);
            name.setText(existing.name);
            token.setText(existing.token);
            pin.setText(existing.pin);
        }
        AlertDialog d = new MaterialAlertDialogBuilder(a)
                .setTitle(existing == null ? R.string.serverAdd : R.string.serverEdit)
                .setView(v)
                .setPositiveButton(R.string.save, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(btn -> {
            String u = url.getText().toString().trim();
            if (TextUtils.isEmpty(u)) {
                url.setError(a.getString(R.string.serverUrlRequired));
                return;
            }
            String p = pin.getText().toString().replace(":", "").trim();
            if (!p.isEmpty() && !p.matches("(?i)[0-9a-f]{64}")) {
                pin.setError(a.getString(R.string.serverPinInvalid));
                return;
            }
            ServerEntry s = existing != null ? existing : new ServerEntry();
            s.url = u;
            s.name = name.getText().toString().trim();
            s.token = token.getText().toString().trim();
            s.pin = p;
            ServerStore.save(a, s);
            d.dismiss();
            onChanged.run();
            test(a, s);
        }));
        d.show();
    }
}
