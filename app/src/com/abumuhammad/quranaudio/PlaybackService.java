package com.abumuhammad.quranaudio;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.File;
import java.io.InputStream;
import java.util.Locale;

public class PlaybackService extends Service {
    public interface Listener { void onEvent(String type, String json); }
    public static Listener listener;

    public static final String PLAY = "qa.PLAY", TOGGLE = "qa.TOGGLE", PAUSE = "qa.PAUSE",
            RESUME = "qa.RESUME", NEXT = "qa.NEXT", PREV = "qa.PREV", SEEK = "qa.SEEK",
            SPEED = "qa.SPEED", STOP = "qa.STOP";
    private static final String CH = "playback";
    private static final int NID = 1001;

    private MediaPlayer player;
    private MediaSession session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String url = "", title = "", artist = "", reciter = "", base = "", photo = "";
    private int surah = 0, startAt = 0;
    private float speed = 1f;
    private boolean adhkar = false, prepared = false, wantPlay = false;
    private int retryCount = 0, playGeneration = 0;
    private boolean triedStreamFallback = false;
    private static volatile boolean playingNow = false;
    public static boolean isPlayingNow() { return playingNow; }

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (player != null && prepared) { emitState("state"); savePos(); }
            handler.postDelayed(this, 1000);
        }
    };

    public static File localFile(Context ctx, String reciter, int surah) {
        return new File(new File(ctx.getFilesDir(), "audio"),
                reciter + "_" + String.format(Locale.US, "%03d", surah) + ".mp3");
    }

    @Override public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CH, "التشغيل", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        session = new MediaSession(this, "QuranAudio");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resumePlayback(); }
            @Override public void onPause() { pausePlayback(); }
            @Override public void onSkipToNext() { skip(1); }
            @Override public void onSkipToPrevious() { skip(-1); }
            @Override public void onSeekTo(long pos) { seekToSec((int) (pos / 1000)); }
            @Override public void onStop() { stopPlayback(); }
        });
        session.setActive(true);
        handler.post(ticker);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        switch (intent.getAction()) {
            case PLAY:
                url = str(intent.getStringExtra("url"));
                title = str(intent.getStringExtra("title"));
                artist = str(intent.getStringExtra("artist"));
                reciter = str(intent.getStringExtra("reciter"));
                base = str(intent.getStringExtra("base"));
                photo = str(intent.getStringExtra("photo"));
                surah = intent.getIntExtra("surah", 0);
                startAt = intent.getIntExtra("startAt", 0);
                speed = intent.getFloatExtra("speed", 1f);
                adhkar = intent.getBooleanExtra("adhkar", false);
                playSource();
                break;
            case TOGGLE:
                if (player == null) restoreAndPlay();
                else if (prepared && player.isPlaying()) pausePlayback();
                else resumePlayback();
                break;
            case PAUSE: pausePlayback(); break;
            case RESUME: if (player == null) restoreAndPlay(); else resumePlayback(); break;
            case NEXT: skip(1); break;
            case PREV: skip(-1); break;
            case SEEK: seekToSec(intent.getIntExtra("sec", 0)); break;
            case SPEED:
                speed = intent.getFloatExtra("speed", 1f);
                applySpeed(); savePrefs();
                break;
            case STOP: stopPlayback(); break;
        }
        return START_STICKY;
    }

    private void playSource() { retryCount = 0; triedStreamFallback = false; playSourceInternal(); }

    private void playSourceInternal() {
        final int gen = ++playGeneration;
        releasePlayer();
        prepared = false; wantPlay = true;
        String source = url;
        if (!triedStreamFallback && !adhkar && surah >= 1 && surah <= 114) {
            File f = localFile(this, reciter, surah);
            if (f.exists() && f.length() > 10000) source = f.getAbsolutePath();
        }
        final boolean usingLocal = !source.equals(url);
        try {
            player = new MediaPlayer();
            player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
            player.setDataSource(source);
            player.setOnInfoListener((mp, what, extra) -> {
                if (gen == playGeneration && what == MediaPlayer.MEDIA_INFO_BUFFERING_START)
                    emit("buffering", "{\"message\":\"جارٍ تحميل الصوت...\"}");
                return true;
            });
            player.setOnPreparedListener(mp -> {
                if (gen != playGeneration) return;
                prepared = true; retryCount = 0;
                if (startAt > 0) mp.seekTo(startAt * 1000);
                applySpeed();
                if (wantPlay) { requestFocus(); mp.start(); }
                updateAll(); emitState("state"); savePrefs();
            });
            player.setOnCompletionListener(mp -> { savePos(); emitState("ended"); updateAll(); });
            player.setOnErrorListener((mp, what, extra) -> {
                if (gen != playGeneration) return true;
                // Downloaded copy may be partial/corrupt: fall back to streaming once.
                if (usingLocal && !triedStreamFallback) {
                    triedStreamFallback = true; retryCount = 0;
                    emit("buffering", "{\"message\":\"جارٍ تحميل الصوت...\"}");
                    handler.postDelayed(() -> { if (gen == playGeneration) playSourceInternal(); }, 300);
                    return true;
                }
                // Large files on a slow connection can fail prepare; retry before giving up.
                if (retryCount < 2) {
                    retryCount++;
                    emit("buffering", "{\"message\":\"جارٍ تحميل الصوت، إعادة المحاولة...\"}");
                    handler.postDelayed(() -> { if (gen == playGeneration) playSourceInternal(); }, 1500);
                    return true;
                }
                emit("error", "{\"message\":\"تعذر تشغيل الصوت، تحقق من الاتصال وحاول مرة أخرى\"}");
                return true;
            });
            player.prepareAsync();
            startForegroundCompat(buildNotification());
            updateAll(); emitState("state");
        } catch (Exception e) {
            if (retryCount < 2) {
                retryCount++;
                handler.postDelayed(() -> { if (gen == playGeneration) playSourceInternal(); }, 1500);
            } else {
                emit("error", "{\"message\":\"تعذر تشغيل الصوت، تحقق من الاتصال وحاول مرة أخرى\"}");
            }
        }
    }

    private void restoreAndPlay() {
        SharedPreferences p = getSharedPreferences("playback", MODE_PRIVATE);
        url = p.getString("url", ""); title = p.getString("title", "");
        artist = p.getString("artist", ""); reciter = p.getString("reciter", "");
        base = p.getString("base", ""); photo = p.getString("photo", "");
        surah = p.getInt("surah", 0); startAt = p.getInt("pos", 0);
        speed = p.getFloat("speed", 1f); adhkar = p.getBoolean("adhkar", false);
        if (!url.isEmpty()) playSource();
    }

    private void skip(int dir) {
        if (adhkar || surah < 1 || base.isEmpty()) return;
        int n = surah + dir;
        if (n < 1 || n > 114) return;
        surah = n; startAt = 0;
        url = base + String.format(Locale.US, "%03d", n) + ".mp3";
        emit("skip", "{\"surah\":" + n + "}");
        playSource();
    }

    private void pausePlayback() {
        if (player != null && prepared && player.isPlaying()) player.pause();
        wantPlay = false; savePos(); updateAll(); emitState("state");
    }

    private void resumePlayback() {
        if (player != null && prepared) { requestFocus(); player.start(); wantPlay = true; }
        updateAll(); emitState("state");
    }

    private void seekToSec(int sec) {
        if (player != null && prepared) player.seekTo(sec * 1000);
        emitState("state");
    }

    private void stopPlayback() {
        savePos();
        releasePlayer();
        stopForeground(true);
        updateWidget();
        emitState("state");
        stopSelf();
    }

    private void applySpeed() {
        if (player != null && prepared && Build.VERSION.SDK_INT >= 23) {
            try { player.setPlaybackParams(player.getPlaybackParams().setSpeed(speed)); }
            catch (Exception ignored) {}
        }
    }

    private void requestFocus() {
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(change -> {
                    if (change == AudioManager.AUDIOFOCUS_LOSS
                            || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pausePlayback();
                }).build();
        audioManager.requestAudioFocus(focusRequest);
    }

    private void releasePlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            player.release(); player = null; prepared = false;
        }
    }

    private int posSec() {
        try { return (player != null && prepared) ? player.getCurrentPosition() / 1000 : startAt; }
        catch (Exception e) { return startAt; }
    }
    private int durSec() {
        try { return (player != null && prepared) ? Math.max(0, player.getDuration() / 1000) : 0; }
        catch (Exception e) { return 0; }
    }
    private boolean playing() {
        try { return player != null && prepared && player.isPlaying(); }
        catch (Exception e) { return false; }
    }

    private void emitState(String type) {
        emit(type, "{\"playing\":" + playing() + ",\"pos\":" + posSec() + ",\"dur\":" + durSec()
                + ",\"reciter\":\"" + esc(reciter) + "\",\"surah\":" + surah
                + ",\"title\":\"" + esc(title) + "\",\"artist\":\"" + esc(artist)
                + "\",\"adhkar\":" + adhkar + "}");
    }
    private void emit(String type, String json) {
        Listener l = listener;
        if (l != null) l.onEvent(type, json);
    }

    private void savePos() {
        if (url.isEmpty()) return;
        getSharedPreferences("playback", MODE_PRIVATE).edit()
                .putInt("pos", posSec()).apply();
    }
    private void savePrefs() {
        getSharedPreferences("playback", MODE_PRIVATE).edit()
                .putString("url", url).putString("title", title).putString("artist", artist)
                .putString("reciter", reciter).putString("base", base).putString("photo", photo)
                .putInt("surah", surah).putInt("pos", posSec()).putFloat("speed", speed)
                .putBoolean("adhkar", adhkar).apply();
    }

    private Bitmap photoBitmap() {
        if (photo.isEmpty()) return null;
        try (InputStream in = getAssets().open(photo)) {
            return BitmapFactory.decodeStream(in);
        } catch (Exception e) { return null; }
    }

    private void updateAll() {
        playingNow = playing();
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durSec() * 1000L);
        Bitmap bmp = photoBitmap();
        if (bmp != null) mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, bmp);
        session.setMetadata(mb.build());
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                        | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP)
                .setState(playing() ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                        posSec() * 1000L, playing() ? speed : 0f)
                .build());
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NID, buildNotification());
        updateWidget();
    }

    private PendingIntent actionIntent(String action, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = new Notification.Builder(this, CH)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title.isEmpty() ? "القرآن الكريم" : title)
                .setContentText(artist)
                .setContentIntent(content)
                .setOngoing(playing())
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_previous, "السابق", actionIntent(PREV, 1)).build())
                .addAction(new Notification.Action.Builder(
                        playing() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing() ? "إيقاف مؤقت" : "تشغيل", actionIntent(TOGGLE, 2)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_next, "التالي", actionIntent(NEXT, 3)).build())
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_menu_close_clear_cancel, "إيقاف", actionIntent(STOP, 4)).build())
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));
        Bitmap bmp = photoBitmap();
        if (bmp != null) b.setLargeIcon(bmp);
        return b.build();
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else startForeground(NID, n);
    }

    private void updateWidget() {
        getSharedPreferences("playback", MODE_PRIVATE).edit()
                .putString("widgetTitle", title.isEmpty() ? "القرآن الكريم"
                        : title + (artist.isEmpty() ? "" : " · " + artist))
                .putBoolean("widgetPlaying", playing()).apply();
        AppWidgetManager mgr = AppWidgetManager.getInstance(this);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(this, QuranWidgetProvider.class));
        for (int id : ids) QuranWidgetProvider.update(this, mgr, id);
    }

    private static String str(String s) { return s == null ? "" : s; }
    private static String esc(String s) {
        return str(s).replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Override public IBinder onBind(Intent intent) { return null; }
    @Override public void onDestroy() {
        handler.removeCallbacks(ticker);
        playingNow = false;
        savePos(); releasePlayer();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
