package com.abdelaziz.videodownloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/** يبقي التحميل شغّالًا عند الخروج من التطبيق، مع إشعار «جارٍ التحميل». */
public class DownloadService extends Service {
    private static final String CHANNEL = "downloads";
    private static int active = 0;

    static synchronized void jobStarted(Context c) {
        active++;
        try { c.startForegroundService(new Intent(c, DownloadService.class)); } catch (Exception ignored) {}
    }

    static synchronized void jobFinished(Context c) {
        active = Math.max(0, active - 1);
        if (active == 0) c.stopService(new Intent(c, DownloadService.class));
        else try { c.startForegroundService(new Intent(c, DownloadService.class)); } catch (Exception ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "التحميلات", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        int n;
        synchronized (DownloadService.class) { n = active; }
        Notification notif = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_download)
                .setContentTitle("محمّل الفيديوهات")
                .setContentText(n > 1 ? "جارٍ تحميل " + n + " ملفات…" : "جارٍ التحميل…")
                .setOngoing(true)
                .setContentIntent(open)
                .build();
        if (android.os.Build.VERSION.SDK_INT >= 29)
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(1, notif);
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
