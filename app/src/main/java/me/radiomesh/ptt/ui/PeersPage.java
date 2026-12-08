/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.text.InputType;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import me.radiomesh.mesh.Bytes;
import me.radiomesh.mesh.Peer;
import me.radiomesh.ptt.R;
import me.radiomesh.ptt.alerts.AlertMessage;
import me.radiomesh.ptt.service.PttService;

/** Peers tab: phones in the current talkgroup (or all), with private call and message buttons. */
final class PeersPage {
    private final Activity mActivity;
    private final Supplier<PttService> mSource;
    private final Runnable mOnCallStarted;
    private final TextView mTitle, mEmpty;
    private final MaterialSwitch mAll;
    private final Adapter mAdapter = new Adapter();

    PeersPage(Activity a, View root, Supplier<PttService> source, Runnable onCallStarted) {
        mActivity = a;
        mSource = source;
        mOnCallStarted = onCallStarted;
        mTitle = root.findViewById(R.id.peersTitle);
        mEmpty = root.findViewById(R.id.peersEmpty);
        mAll = root.findViewById(R.id.peersAll);
        RecyclerView list = root.findViewById(R.id.peersList);
        list.setLayoutManager(new LinearLayoutManager(a));
        list.setAdapter(mAdapter);
        mAll.setOnCheckedChangeListener((b, on) -> render(mSource.get()));
    }

    void render(PttService s) {
        PttService.Talkgroup tg = s != null ? s.getCurrentTalkgroup() : null;
        boolean all = mAll.isChecked() || tg == null;
        List<Peer> peers = s == null ? new ArrayList<>() : s.getPeers(all ? null : tg);
        int online = 0;
        for (Peer p : peers) if (p.isOnline()) online++;
        mTitle.setText(all ? mActivity.getString(R.string.peersTitleAll, online, peers.size())
                : mActivity.getString(R.string.peersTitleTg, tg.name, online, peers.size()));
        mAdapter.set(peers);
        mEmpty.setVisibility(peers.isEmpty() ? View.VISIBLE : View.GONE);
        mEmpty.setText(s == null || s.getRadioState() == PttService.RadioState.OFFLINE
                ? R.string.peersOffline : R.string.peersNone);
    }

    private String status(Peer p) {
        String via;
        switch (p.via) {
            case SERVER:
                via = mActivity.getString(R.string.viaServer);
                break;
            case LAN:
                via = mActivity.getString(R.string.viaLan);
                break;
            case DIRECT:
                via = mActivity.getString(R.string.viaDirect);
                break;
            case STATIC:
                via = mActivity.getString(R.string.viaStatic);
                break;
            case RELAY:
                via = mActivity.getString(R.string.viaRelay);
                break;
            default:
                long seen = Math.max(p.lastHeard, p.announced);
                via = seen > 0 ? mActivity.getString(R.string.peerLastSeen, DateUtils.getRelativeTimeSpanString(seen,
                        System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE))
                        : mActivity.getString(R.string.stateOffline);
        }
        return via + " · " + p.shortId();
    }

    private void call(Peer p) {
        PttService s = mSource.get();
        if (s == null) return;
        s.startPrivateCall(p);
        Toast.makeText(mActivity, mActivity.getString(R.string.privateStarted, p.displayName()), Toast.LENGTH_SHORT).show();
        mOnCallStarted.run();
    }

    private void message(Peer p) {
        EditText input = new EditText(mActivity);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setHint(R.string.alertsTypeHint);
        int pad = (int) (20 * mActivity.getResources().getDisplayMetrics().density);
        FrameLayout box = new FrameLayout(mActivity);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        new MaterialAlertDialogBuilder(mActivity)
                .setTitle(mActivity.getString(R.string.messageTo, p.displayName()))
                .setMessage(p.isOnline() ? null : mActivity.getString(R.string.messageOffline))
                .setView(box)
                .setPositiveButton(R.string.alertsSend, (d, w) -> {
                    PttService s = mSource.get();
                    if (s == null) return;
                    PttService.AlertResult r = s.sendPrivateMessage(p, input.getText().toString(), AlertMessage.Level.TEXT);
                    int msg = r == PttService.AlertResult.SENT ? R.string.messageSentPrivate
                            : r == PttService.AlertResult.NO_RECIPIENTS ? R.string.messageNoKey
                            : r == PttService.AlertResult.EMPTY ? R.string.alertsTypeFirst : R.string.alertFailed;
                    Toast.makeText(mActivity, msg, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private final class Adapter extends RecyclerView.Adapter<Holder> {
        private List<Peer> mItems = new ArrayList<>();

        void set(List<Peer> items) {
            mItems = items;
            notifyDataSetChanged();
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_peer, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            Peer p = mItems.get(position);
            h.name.setText(p.displayName());
            h.status.setText(status(p));
            int color = ContextCompat.getColor(mActivity, p.isOnline() ? R.color.rx : R.color.textMuted);
            h.dot.getBackground().mutate().setTint(color);
            h.name.setAlpha(p.isOnline() ? 1f : 0.6f);
            h.call.setEnabled(p.isOnline());
            h.call.setAlpha(p.isOnline() ? 1f : 0.35f);
            h.call.setOnClickListener(v -> call(p));
            h.message.setOnClickListener(v -> message(p));
            h.itemView.setOnClickListener(v -> new MaterialAlertDialogBuilder(mActivity)
                    .setTitle(p.displayName())
                    .setMessage(mActivity.getString(R.string.peerDetails, status(p), Bytes.hex(p.nodeId)))
                    .setPositiveButton(R.string.peerCall, (d, w) -> call(p))
                    .setNeutralButton(R.string.peerMessage, (d, w) -> message(p))
                    .setNegativeButton(R.string.close, null)
                    .show());
        }
    }

    private static final class Holder extends RecyclerView.ViewHolder {
        final View dot;
        final TextView name, status;
        final ImageButton call, message;

        Holder(View v) {
            super(v);
            dot = v.findViewById(R.id.peerDot);
            name = v.findViewById(R.id.peerName);
            status = v.findViewById(R.id.peerStatus);
            call = v.findViewById(R.id.peerCall);
            message = v.findViewById(R.id.peerMessage);
        }
    }
}
