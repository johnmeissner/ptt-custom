/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.app.Activity;
import android.text.format.DateUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

import me.radiomesh.ptt.R;
import me.radiomesh.ptt.audio.Recordings;
import me.radiomesh.ptt.service.PttService;

/** The last 30 received transmissions: tap one to play it again, tap again to stop. */
final class ReplayDialog {
    private final Activity mActivity;
    private final Supplier<PttService> mService;
    private final Adapter mAdapter = new Adapter();
    private AlertDialog mDialog;
    private TextView mEmpty;

    ReplayDialog(Activity a, Supplier<PttService> service) {
        mActivity = a;
        mService = service;
    }

    void show() {
        View v = LayoutInflater.from(mActivity).inflate(R.layout.dialog_replay, null);
        ListView list = v.findViewById(R.id.replayList);
        mEmpty = v.findViewById(R.id.replayEmpty);
        list.setAdapter(mAdapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            PttService s = mService.get();
            if (s == null) return;
            Recordings.Recording r = mAdapter.items.get(pos);
            if (r.id.equals(s.getReplaying())) s.stopReplay();
            else s.replay(r);
            refresh();
        });
        mDialog = new MaterialAlertDialogBuilder(mActivity)
                .setTitle(mActivity.getString(R.string.replayTitle, Recordings.MAX))
                .setView(v)
                .setPositiveButton(R.string.close, null)
                .setOnDismissListener(d -> mDialog = null)
                .show();
        refresh();
    }

    boolean isShowing() {
        return mDialog != null && mDialog.isShowing();
    }

    /** Called when the radio state changes (new recording, replay finished). */
    void refresh() {
        if (!isShowing()) return;
        PttService s = mService.get();
        mAdapter.items = s != null ? s.getRecordings() : new ArrayList<>();
        mAdapter.playing = s != null ? s.getReplaying() : null;
        mAdapter.notifyDataSetChanged();
        mEmpty.setVisibility(mAdapter.items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private final class Adapter extends BaseAdapter {
        List<Recordings.Recording> items = new ArrayList<>();
        String playing;

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView != null ? convertView
                    : LayoutInflater.from(mActivity).inflate(R.layout.item_replay, parent, false);
            Recordings.Recording r = items.get(position);
            boolean on = r.id.equals(playing);
            ImageView icon = v.findViewById(R.id.replayIcon);
            icon.setImageResource(on ? R.drawable.ic_stop : R.drawable.ic_play);
            icon.setColorFilter(ContextCompat.getColor(mActivity, on ? R.color.rx : R.color.accent));
            ((TextView) v.findViewById(R.id.replayFrom)).setText(r.from);
            String where = r.isPrivate() ? mActivity.getString(R.string.privateLabel) : r.talkgroup;
            String when = DateUtils.formatDateTime(mActivity, r.started, DateUtils.FORMAT_SHOW_TIME);
            CharSequence ago = DateUtils.getRelativeTimeSpanString(r.started, System.currentTimeMillis(),
                    DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE);
            long sec = Math.max(1, Math.round(r.durationMs() / 1000.0));
            String len = sec < 60 ? sec + " s" : String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60);
            ((TextView) v.findViewById(R.id.replayInfo)).setText(where + " · " + when + " (" + ago + ") · " + len);
            return v;
        }
    }
}
