package com.abumuhammad.quranaudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONObject;

public class PrayerReceiver extends BroadcastReceiver {
    public interface Listener { void onEvent(String type, String json); }
    public static Listener listener;

    public static final String ACTION_STOP = "com.abumuhammad.quranaudio.STOP_ADHAN";
    static final String CHANNEL = "prayer";
    static final int NOTIFICATION_ID = 3001;

    // Fallback player, used only if Android refuses to start the foreground
    // adhan service from the alarm broadcast.
    private static MediaPlayer player;
    private static volatile boolean fallbackPlaying = false;
    private static volatile String fallbackTitle = "";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAdhan(ctx);
            return;
        }
        String title = intent == null ? null : intent.getStringExtra("title");
        if (title == null) title = "الصلاة";
        String sound = intent == null ? null : intent.getStringExtra("sound");
        if (sound == null) sound = "adhan";

        Intent service = new Intent(ctx, AdhanService.class)
                .setAction(AdhanService.ACTION_PLAY)
                .putExtra("title", title)
                .putExtra("sound", sound);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(service);
            else ctx.startService(service);
        } catch (RuntimeException e) {
            // Android may refuse a foreground-service start from the
            // background; fall back to playing here so the adhan still
            // sounds, with the same stop action on the notification.
            playFallback(ctx, title, sound);
        }
    }

    static void ensureChannel(Context ctx) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(
                CHANNEL, "تنبيه الصلاة", NotificationManager.IMPORTANCE_HIGH);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    static Notification buildNotification(Context ctx, String title, PendingIntent stopIntent) {
        return buildNotification(ctx, title, stopIntent, false);
    }

    static Notification buildNotification(Context ctx, String title,
                                          PendingIntent stopIntent, boolean test) {
        ensureChannel(ctx);
        Intent open = new Intent(ctx, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("adhanPlaying", true);
        PendingIntent content = PendingIntent.getActivity(ctx, 3000, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(test ? title : "حان وقت " + title)
                .setContentText((test ? "تجربة الصوت تعمل الآن" : "الأذان يعمل الآن")
                        + " — اضغط «إيقاف الأذان» أو زر رفع/خفض الصوت لإسكاته")
                .setContentIntent(content)
                .setDeleteIntent(stopIntent)
                .setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel,
                        "إيقاف الأذان", stopIntent).build())
                .build();
    }

    static PendingIntent stopBroadcastIntent(Context ctx) {
        Intent stop = new Intent(ctx, PrayerReceiver.class).setAction(ACTION_STOP);
        return PendingIntent.getBroadcast(ctx, 3002, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void playFallback(Context ctx, String title, String sound) {
        stopFallbackPlayer();
        try {
            player = new MediaPlayer();
            player.setWakeMode(ctx.getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            setDataSource(ctx, player, sound);
            player.setOnCompletionListener(mp -> finishFallback(ctx));
            player.setOnErrorListener((mp, what, extra) -> { finishFallback(ctx); return true; });
            player.prepare();
            player.start();
            fallbackPlaying = true;
            fallbackTitle = title;
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIFICATION_ID,
                    buildNotification(ctx, title, stopBroadcastIntent(ctx)));
            emitState();
        } catch (Exception e) {
            finishFallback(ctx);
        }
    }

    static void setDataSource(Context ctx, MediaPlayer mp, String sound) throws Exception {
        if ("adhan".equals(sound)) {
            AssetFileDescriptor afd = ctx.getAssets().openFd("adhan.mp3");
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            afd.close();
        } else if ("default".equals(sound)) {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            mp.setDataSource(ctx, uri);
        } else {
            mp.setDataSource(ctx, Uri.parse(sound));
        }
    }

    private static void stopFallbackPlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            player.release();
            player = null;
        }
        fallbackPlaying = false;
    }

    private static void finishFallback(Context ctx) {
        stopFallbackPlayer();
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        emitState();
    }

    /** Stops the currently sounding adhan only; scheduled prayer alarms and
     *  adhan sound settings are untouched. */
    public static void stopAdhan(Context ctx) {
        // Stop the foreground service (its onDestroy releases the player and
        // removes the notification) and any fallback player.
        try { ctx.stopService(new Intent(ctx, AdhanService.class)); }
        catch (Exception ignored) {}
        finishFallback(ctx);
        emitState();
    }

    public static boolean isPlaying() {
        return fallbackPlaying || AdhanService.isPlaying();
    }

    public static String currentTitle() {
        String t = AdhanService.currentTitle();
        return t.isEmpty() ? fallbackTitle : t;
    }

    static void emitState() {
        Listener l = listener;
        if (l != null) {
            l.onEvent("adhan", "{\"playing\":" + isPlaying()
                    + ",\"title\":" + JSONObject.quote(currentTitle()) + "}");
        }
    }
}
