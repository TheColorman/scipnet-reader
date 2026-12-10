package org.scipnet.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** Keeps user-requested work running when the reader moves to the background. */
public final class DownloadService extends Service {
    private static final String CHANNEL = "downloads";
    private static final int NOTICE = 1;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
                getText(R.string.nav_downloads), NotificationManager.IMPORTANCE_LOW));
        PendingIntent openReader = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(getText(R.string.download_notification_title))
                .setContentText(getText(R.string.download_notification_text))
                .setContentIntent(openReader)
                .setOngoing(true)
                .build();
        startForeground(NOTICE, notification);
        Downloads.attach(this, startId);
        return START_NOT_STICKY;
    }

    @Override
    public void onTimeout(int startId, int foregroundServiceType) {
        Downloads.pause(this);
        stopSelf(startId);
    }

    @Override
    public void onDestroy() {
        Downloads.detach(this);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
