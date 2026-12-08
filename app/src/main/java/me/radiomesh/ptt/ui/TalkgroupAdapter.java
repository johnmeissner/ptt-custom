/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import java.util.ArrayList;
import java.util.List;

import me.radiomesh.ptt.R;
import me.radiomesh.ptt.service.PttService.Talkgroup;

/** Talkgroup (channel) list. Tap to switch; the active one is highlighted. */
class TalkgroupAdapter extends RecyclerView.Adapter<TalkgroupAdapter.Holder> {
    interface OnSelect {
        void onSelect(Talkgroup tg);
    }

    private final OnSelect mOnSelect;
    private List<Talkgroup> mItems = new ArrayList<>();
    private int mCurrentId = Integer.MIN_VALUE;
    private int mStatus; // 0 idle, 1 rx, 2 tx (shown on the active row)

    TalkgroupAdapter(OnSelect onSelect) {
        mOnSelect = onSelect;
        setHasStableIds(true);
    }

    void update(List<Talkgroup> items, int currentId, int status) {
        boolean same = items.size() == mItems.size();
        if (same) {
            for (int i = 0; i < items.size(); i++) {
                Talkgroup a = items.get(i), b = mItems.get(i);
                if (a.id != b.id || !a.name.equals(b.name) || a.online != b.online || a.members != b.members) {
                    same = false;
                    break;
                }
            }
        }
        boolean changedSel = currentId != mCurrentId || status != mStatus;
        mItems = items;
        mCurrentId = currentId;
        mStatus = status;
        if (!same || changedSel) notifyDataSetChanged();
    }

    int indexOfCurrent() {
        for (int i = 0; i < mItems.size(); i++) if (mItems.get(i).id == mCurrentId) return i;
        return -1;
    }

    @Override
    public long getItemId(int position) {
        return mItems.get(position).id;
    }

    @Override
    public int getItemCount() {
        return mItems.size();
    }

    @NonNull
    @Override
    public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_talkgroup, parent, false);
        return new Holder(v);
    }

    @Override
    public void onBindViewHolder(@NonNull Holder h, int position) {
        Talkgroup tg = mItems.get(position);
        boolean active = tg.id == mCurrentId;
        h.name.setText(tg.name);
        float density = h.itemView.getResources().getDisplayMetrics().density;
        h.name.setPaddingRelative((int) (tg.depth * 18 * density), 0, 0, 0);
        h.itemView.setSelected(active);
        h.bar.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        int iconColor = ContextCompat.getColor(h.itemView.getContext(), active ? R.color.accent : R.color.textMuted);
        h.icon.setColorFilter(iconColor);
        h.name.setTextColor(ContextCompat.getColor(h.itemView.getContext(), active ? R.color.text : R.color.textSecondary));
        if (active && mStatus != 0) {
            h.status.setVisibility(View.VISIBLE);
            h.status.setText(mStatus == 2 ? R.string.badgeTx : R.string.badgeRx);
            h.status.setBackgroundResource(mStatus == 2 ? R.drawable.badge_tx : R.drawable.badge_rx);
        } else if (active) {
            h.status.setVisibility(View.VISIBLE);
            h.status.setText(R.string.badgeActive);
            h.status.setBackgroundResource(R.drawable.badge_active);
        } else {
            h.status.setVisibility(View.GONE);
        }
        h.members.setText(tg.members == 0 ? ""
                : h.itemView.getContext().getString(R.string.tgOnline, tg.online, tg.members));
        h.itemView.setOnClickListener(v -> {
            if (!active) mOnSelect.onSelect(tg);
        });
    }

    static final class Holder extends RecyclerView.ViewHolder {
        final View bar;
        final ImageView icon;
        final TextView name;
        final TextView status;
        final TextView members;

        Holder(View v) {
            super(v);
            bar = v.findViewById(R.id.tgBar);
            icon = v.findViewById(R.id.tgIcon);
            name = v.findViewById(R.id.tgName);
            status = v.findViewById(R.id.tgStatus);
            members = v.findViewById(R.id.tgMembers);
        }
    }
}
