/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.audio;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * The last {@value #MAX} received transmissions, for replay. Kept as the Opus frames that came in
 * (about 2 KB per second of speech) and in memory only: decrypted audio is never written to
 * storage, so it's gone when the radio is turned off.
 */
public final class Recordings {
    public static final int MAX = 30;
    /** Longest part of one transmission that is kept (frames are 20 ms). */
    private static final int MAX_FRAMES = 5 * 60 * 50;

    public static final class Recording {
        public final String id;
        public final String from;
        /** Talkgroup name, or null for a private call. */
        public final String talkgroup;
        public final long started;
        long ended;
        final List<byte[]> frames = new ArrayList<>();

        Recording(String id, String from, String talkgroup, long started) {
            this.id = id;
            this.from = from;
            this.talkgroup = talkgroup;
            this.started = started;
        }

        public boolean isPrivate() {
            return talkgroup == null;
        }

        public long durationMs() {
            return frames.size() * (long) Opus.FRAME_MS;
        }

        public boolean inProgress() {
            return ended == 0;
        }
    }

    private final LinkedList<Recording> mDone = new LinkedList<>();
    private final Map<String, Recording> mActive = new LinkedHashMap<>();

    public synchronized void start(String id, String from, String talkgroup) {
        mActive.put(id, new Recording(id, from, talkgroup, System.currentTimeMillis()));
    }

    /** Adds one received packet (several Opus frames). */
    public synchronized void add(String id, byte[] payload) {
        Recording r = mActive.get(id);
        if (r == null || r.frames.size() >= MAX_FRAMES) return;
        r.frames.addAll(Opus.unpack(payload));
    }

    public synchronized void end(String id) {
        Recording r = mActive.remove(id);
        if (r == null || r.frames.isEmpty()) return;
        r.ended = System.currentTimeMillis();
        mDone.addFirst(r);
        while (mDone.size() > MAX) mDone.removeLast();
    }

    /** Newest first. */
    public synchronized List<Recording> list() {
        return new ArrayList<>(mDone);
    }

    public synchronized Recording find(String id) {
        for (Recording r : mDone) if (r.id.equals(id)) return r;
        return null;
    }

    synchronized List<byte[]> frames(Recording r) {
        return new ArrayList<>(r.frames);
    }

    public synchronized void clear() {
        mDone.clear();
        mActive.clear();
    }
}
