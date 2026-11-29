package com.wowee.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/**
 * Keeps the launcher's process (and so the offline server's MariaDB / authserver / worldserver,
 * its children) alive while a game plays in its own process. Its notification stops the server.
 */
public class OfflineService extends Service {
    static final String ACTION_STOP = "com.wowee.launcher.OFFLINE_STOP";
    private static final String CHANNEL = "offline";

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Офлайн-сервер", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            new Thread(() -> OfflineServer.get(this).stop(), "offline-stop").start();
            return START_NOT_STICKY;
        }
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, HubActivity.class),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, OfflineService.class).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Офлайн-сервер WoW")
            .setContentText("Работает на телефоне (" + OfflineServer.get(this).lanAddress() + ")")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(new Notification.Action.Builder(null, "Остановить", stop).build())
            .build();
        /* SPECIAL_USE foreground-service type is an Android 14 constant; Android 11 only knows
         * the older types, so use the 2-argument overload there. */
        if (android.os.Build.VERSION.SDK_INT >= 34)
            startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else
            startForeground(7, n);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
