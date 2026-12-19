package com.abumuhammad.quranaudio;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.KeyEvent;

/**
 * Foreground service that plays the adhan so it can be silenced instantly:
 *  - the «إيقاف الأذان» action on its ongoing notification, and
 *  - either hardware volume key (up or down), like an alarm clock.
 *
 * Volume keys: the media session advertises remote ("cast-style") volume
 * handling, so while the adhan is playing Android routes volume-key presses
 * to this session's VolumeProvider instead of changing the device volume.
 * Any up/down adjustment stops the adhan. Android only delivers volume keys
 * this way while a media session is active and playing; if the app process
 * is fully killed there is no adhan playing and nothing to intercept.
 */
public class AdhanService extends Service {
    public static final String ACTION_PLAY = "qa.ADHAN_PLAY";
    public static final String ACTION_STOP = "qa.ADHAN_STOP";

    private static volatile boolean playing = false;
    private static volatile String title = "";

    private MediaPlayer player;
    private MediaSession session;

    public static boolean isPlaying() { return playing; }
    public static String currentTitle() { return playing ? title : ""; }

    @Override public void onCreate() {
        super.onCreate();
        session = new MediaSession(this, "QuranAdhan");
        session.setCallback(new MediaSession.Callback() {
            @Override public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent ev = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (ev != null && ev.getAction() == KeyEvent.ACTION_DOWN) {
                    int code = ev.getKeyCode();
                    if (code == KeyEvent.KEYCODE_VOLUME_UP
                            || code == KeyEvent.KEYCODE_VOLUME_DOWN
                            || code == KeyEvent.KEYCODE_MEDIA_STOP
                            || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                            || code == KeyEvent.KEYCODE_HEADSETHOOK) {
                        stopAdhan();
                        return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
            @Override public void onStop() { stopAdhan(); }
            @Override public void onPause() { stopAdhan(); }
        });
        // Remote volume handling: volume-key presses reach onAdjustVolume /
        // onSetVolumeTo instead of changing the device volume.
        session.setPlaybackToRemote(new VolumeProvider(
                VolumeProvider.VOLUME_CONTROL_ABSOLUTE, 100, 50) {
            @Override public void onAdjustVolume(int direction) {
                if (direction != 0) stopAdhan();
            }
            @Override public void onSetVolumeTo(int volume) {
                stopAdhan();
            }
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopAdhan();
            return START_NOT_STICKY;
        }
        String t = intent == null ? null : intent.getStringExtra("title");
        title = t == null ? "الصلاة" : t;
        String sound = intent == null ? null : intent.getStringExtra("sound");
        if (sound == null) sound = "adhan";

        // Must call startForeground promptly after startForegroundService.
        boolean test = intent != null && intent.getBooleanExtra("test", false);
        startForegroundCompat(PrayerReceiver.buildNotification(
                this, title, stopServiceIntent(), test));
        play(sound);
        return START_NOT_STICKY;
    }

    private PendingIntent stopServiceIntent() {
        Intent stop = new Intent(this, AdhanService.class).setAction(ACTION_STOP);
        return PendingIntent.getService(this, 3003, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void play(String sound) {
        releasePlayer();
        try {
            player = new MediaPlayer();
            player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            PrayerReceiver.setDataSource(this, player, sound);
            player.setOnCompletionListener(mp -> stopAdhan());
            player.setOnErrorListener((mp, what, extra) -> { stopAdhan(); return true; });
            player.prepare();
            player.start();
            playing = true;
            updateSession(true);
            PrayerReceiver.emitState();
        } catch (Exception e) {
            stopAdhan();
        }
    }

    private void updateSession(boolean isPlaying) {
        if (session == null) return;
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE,
                        title.startsWith("تجربة") ? title : "حان وقت " + title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "الأذان")
                .build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_STOP | PlaybackState.ACTION_PAUSE)
                .setState(isPlaying ? PlaybackState.STATE_PLAYING
                                : PlaybackState.STATE_STOPPED,
                        0, isPlaying ? 1f : 0f)
                .build());
        session.setActive(isPlaying);
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            player.release();
            player = null;
        }
        playing = false;
    }

    /** Stops only the sounding adhan; future prayer alarms stay scheduled. */
    private void stopAdhan() {
        releasePlayer();
        updateSession(false);
        stopForeground(true);
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(PrayerReceiver.NOTIFICATION_ID);
        PrayerReceiver.emitState();
        stopSelf();
    }

    private void startForegroundCompat(android.app.Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(PrayerReceiver.NOTIFICATION_ID, n,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(PrayerReceiver.NOTIFICATION_ID, n);
        }
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        releasePlayer();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        NotificationManager nm =
                (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(PrayerReceiver.NOTIFICATION_ID);
        PrayerReceiver.emitState();
        super.onDestroy();
    }
}
