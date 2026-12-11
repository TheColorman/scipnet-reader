package org.scipnet.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;

import java.util.List;

/** Keeps user-requested work running when the reader moves to the background. */
public final class DownloadService extends Service {
    private static final String CHANNEL = "downloads";
    private static final int NOTICE = 1;
    private static final int SUMMARY = 2;
    static final String OPEN_DOWNLOADS = "org.scipnet.reader.OPEN_DOWNLOADS";

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager notifications = manager(this);
        notifications.cancel(SUMMARY);
        Notification notification = builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(getText(R.string.download_notification_title))
                .setContentText(getText(R.string.download_notification_text))
                .setOngoing(true)
                .setProgress(0, 0, true)
                .build();
        startForeground(NOTICE, notification);
        Downloads.attach(this, startId);
        return START_NOT_STICKY;
    }

    void update(List<Downloads.Job> jobs, boolean online, boolean paused) {
        int saved = 0;
        int pending = 0;
        String title = null;
        for (Downloads.Job job : jobs) {
            if (job.state() == Downloads.State.QUEUED || job.state() == Downloads.State.RUNNING) {
                saved += job.saved();
                pending += job.pending();
                if (title == null) {
                    title = job.title();
                }
            }
        }
        if (title == null || !allowed(this)) {
            return;
        }
        String progress = getString(R.string.download_notification_progress, saved, pending);
        String state = paused ? getString(R.string.download_notification_paused)
                : !online ? getString(R.string.download_notification_offline) : progress;
        manager(this).notify(NOTICE, builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(state)
                .setStyle(new Notification.BigTextStyle().bigText(state.equals(progress) ? progress : state + "\n" + progress))
                .setProgress(Math.max(1, saved + pending), saved, !online || paused)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build());
    }

    static void finished(Context context, Downloads.Job job) {
        if (!allowed(context)) {
            return;
        }
        int label = switch (job.state()) {
            case COMPLETE -> R.string.download_notification_complete;
            case CANCELLED -> R.string.download_notification_cancelled;
            case FAILED -> R.string.download_notification_failed;
            default -> R.string.download_notification_partial;
        };
        manager(context).notify(SUMMARY, builder(context)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(context.getString(label, job.title()))
                .setContentText(context.getString(R.string.download_notification_result, job.saved(), job.failed()))
                .setAutoCancel(true)
                .build());
    }

    private static boolean allowed(Context context) {
        return Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static NotificationManager manager(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                context.getText(R.string.nav_downloads), NotificationManager.IMPORTANCE_LOW));
        return manager;
    }

    private static Notification.Builder builder(Context context) {
        Intent intent = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(OPEN_DOWNLOADS, true);
        PendingIntent open = PendingIntent.getActivity(context, 1, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(context, CHANNEL).setContentIntent(open);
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
