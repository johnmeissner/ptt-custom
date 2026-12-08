/*
 * Mesh PTT — GPLv3 or later, see LICENSE.
 */

package me.radiomesh.ptt;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import me.radiomesh.ptt.managed.ManagedConfig;
import me.radiomesh.ptt.ui.MainActivity;

/**
 * Opens the app after boot and after an update when start_on_boot is on, so a phone with an
 * auto_connect server is back on the air without anyone touching it.
 *
 * Android 14+ doesn't allow starting a microphone service from BOOT_COMPLETED, so the activity is
 * opened instead (needs "Display over other apps" on Android 10+); otherwise a notification asks
 * the user to tap.
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "PttBoot";
    private static final int NOTIFICATION_ID = 4242;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : null;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !"android.intent.action.QUICKBOOT_POWERON".equals(action)) {
            return;
        }
        ManagedConfig.syncSettings(context);
        if (!Prefs.bool(context, Prefs.START_ON_BOOT, false)) return;
        Log.i(TAG, "Starting after " + action);
        Intent launch = new Intent(context, MainActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (canStartFromBackground(context)) {
            try {
                context.startActivity(launch);
                return;
            } catch (RuntimeException e) {
                Log.w(TAG, "Could not open app from background", e);
            }
        }
        PendingIntent pi = PendingIntent.getActivity(context, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(context, PttApp.CHANNEL_STARTUP)
                .setSmallIcon(R.drawable.ic_stat_ptt)
                .setContentTitle(context.getString(R.string.bootNotificationTitle))
                .setContentText(context.getString(R.string.bootNotificationText))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi);
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, b.build());
        } catch (SecurityException e) {
            Log.w(TAG, "No notification permission", e);
        }
    }

    public static boolean canStartFromBackground(Context context) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || android.provider.Settings.canDrawOverlays(context);
    }
}
