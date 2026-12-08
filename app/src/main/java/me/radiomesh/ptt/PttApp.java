/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt;

import android.app.Application;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.Build;

import me.radiomesh.ptt.managed.ManagedConfig;

public class PttApp extends Application {
    public static final String CHANNEL_CONNECTION = "connection";
    public static final String CHANNEL_STARTUP = "startup";
    public static final String CHANNEL_ALERTS = "alerts";

    @Override
    public void onCreate() {
        super.onCreate();
        ManagedConfig.syncSettings(this);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) {
                NotificationChannel conn = new NotificationChannel(CHANNEL_CONNECTION,
                        getString(R.string.channelConnection), NotificationManager.IMPORTANCE_LOW);
                conn.setShowBadge(false);
                nm.createNotificationChannel(conn);
                // The app plays its own alarm and vibration, so the channel stays silent.
                NotificationChannel alerts = new NotificationChannel(CHANNEL_ALERTS,
                        getString(R.string.channelAlerts), NotificationManager.IMPORTANCE_HIGH);
                alerts.setSound(null, null);
                alerts.enableVibration(false);
                alerts.setBypassDnd(true);
                alerts.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(alerts);
                nm.createNotificationChannel(new NotificationChannel(CHANNEL_STARTUP,
                        getString(R.string.channelStartup), NotificationManager.IMPORTANCE_HIGH));
            }
        }
    }
}
