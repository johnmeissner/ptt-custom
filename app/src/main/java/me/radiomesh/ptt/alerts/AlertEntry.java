/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt.alerts;

/** One line of the alert/message history. */
public final class AlertEntry {
    public final AlertMessage.Level level;
    public final String text;
    public final String from;
    public final String talkgroup;
    public final long time;
    public final boolean outgoing;
    public boolean acknowledged;

    public AlertEntry(AlertMessage.Level level, String text, String from, String talkgroup, long time,
                      boolean outgoing) {
        this.level = level;
        this.text = text;
        this.from = from;
        this.talkgroup = talkgroup;
        this.time = time;
        this.outgoing = outgoing;
    }
}
