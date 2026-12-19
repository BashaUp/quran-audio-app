package com.abumuhammad.quranaudio;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.KeyEvent;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;

public class MainActivity extends Activity {
    private WebView webView;
    private volatile boolean downloadCancelled = false;
    private volatile boolean updateCancelled = false;
    private volatile boolean pendingInstall = false;
    private static final int REQ_LOCATION = 10, REQ_NOTIF = 11, REQ_SOUND = 12;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // Embedded Google Form (تواصل معنا) needs third-party cookies to submit
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new Bridge(), "Android");
        setContentView(webView);
        PlaybackService.listener = this::sendEvent;
        PrayerReceiver.listener = this::sendEvent;
        webView.loadUrl("file:///android_asset/index.html");
        requestNotificationPermission();
    }

    @Override protected void onResume() {
        super.onResume();
        PlaybackService.listener = this::sendEvent;
        PrayerReceiver.listener = this::sendEvent;
        PrayerReceiver.emitState();
        if (pendingInstall) {
            pendingInstall = false;
            if (Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls()) {
                launchInstaller();
            } else {
                sendEvent("updateInstall",
                        "{\"state\":\"denied\",\"error\":\"لم يُسمح بالتثبيت من هذا التطبيق. فعّل السماح ثم اضغط تحديث الآن مرة أخرى.\"}");
            }
        }
    }

    private void sendEvent(String type, String json) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.onNative&&window.onNative(" + JSONObject.quote(type) + "," + json + ")",
                        null);
            }
        });
    }

    private void service(Intent i) {
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
    }

    public class Bridge {
        @JavascriptInterface
        public void play(String url, String title, String artist, String reciter,
                         int surah, String base, String photo, int startAt,
                         float speed, boolean adhkar) {
            Intent i = new Intent(MainActivity.this, PlaybackService.class)
                    .setAction(PlaybackService.PLAY)
                    .putExtra("url", url).putExtra("title", title).putExtra("artist", artist)
                    .putExtra("reciter", reciter).putExtra("surah", surah).putExtra("base", base)
                    .putExtra("photo", photo).putExtra("startAt", startAt)
                    .putExtra("speed", speed).putExtra("adhkar", adhkar);
            service(i);
        }
        @JavascriptInterface public void pause() { service(act(PlaybackService.PAUSE)); }
        @JavascriptInterface public void resume() { service(act(PlaybackService.RESUME)); }
        @JavascriptInterface public void toggle() { service(act(PlaybackService.TOGGLE)); }
        @JavascriptInterface public void seekTo(int sec) {
            service(act(PlaybackService.SEEK).putExtra("sec", sec));
        }
        @JavascriptInterface public void setSpeed(float speed) {
            service(act(PlaybackService.SPEED).putExtra("speed", speed));
        }
        @JavascriptInterface public void stopPlayback() { service(act(PlaybackService.STOP)); }
        private Intent act(String a) {
            return new Intent(MainActivity.this, PlaybackService.class).setAction(a);
        }

        @JavascriptInterface
        public String listDownloads() {
            JSONArray arr = new JSONArray();
            File dir = new File(getFilesDir(), "audio");
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    if (name.endsWith(".mp3") && f.length() > 10000) arr.put(name);
                }
            }
            return arr.toString();
        }

        @JavascriptInterface
        public void download(String url, String reciter, int surah) {
            downloadCancelled = false;
            new Thread(() -> doDownload(url, reciter, surah)).start();
        }
        @JavascriptInterface public void cancelDownload() { downloadCancelled = true; }

        @JavascriptInterface
        public void deleteDownload(String reciter, int surah) {
            File f = PlaybackService.localFile(MainActivity.this, reciter, surah);
            if (f.exists()) f.delete();
        }

        @JavascriptInterface
        public void schedulePrayers(String queueJson) {
            try {
                AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
                JSONArray q = new JSONArray(queueJson);
                for (int i = 0; i < q.length(); i++) {
                    JSONObject o = q.getJSONObject(i);
                    long time = o.getLong("time");
                    if (time <= System.currentTimeMillis()) continue;
                    Intent intent = new Intent(MainActivity.this, PrayerReceiver.class)
                            .setAction("com.abumuhammad.quranaudio.PRAYER_TIME")
                            .putExtra("title", o.optString("title", "الصلاة"))
                            .putExtra("sound", o.optString("sound", "adhan"));
                    PendingIntent pi = PendingIntent.getBroadcast(
                            MainActivity.this, 2000 + i, intent,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pi);
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void cancelPrayers() {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            for (int i = 0; i < 64; i++) {
                Intent intent = new Intent(MainActivity.this, PrayerReceiver.class)
                        .setAction("com.abumuhammad.quranaudio.PRAYER_TIME");
                PendingIntent pi = PendingIntent.getBroadcast(
                        MainActivity.this, 2000 + i, intent,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.cancel(pi);
            }
        }

        @JavascriptInterface public void requestLocation() { MainActivity.this.requestLocation(); }

        @JavascriptInterface
        public void pickSound() {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("audio/*")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { startActivityForResult(i, REQ_SOUND); } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openUrl(String url) {
            runOnUiThread(() -> {
                try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
                catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void downloadUpdate(String url, String expectedSize) {
            updateCancelled = false;
            long expected = 0;
            try { expected = Long.parseLong(expectedSize); } catch (Exception ignored) {}
            final long exp = expected;
            new Thread(() -> doDownloadUpdate(url, exp)).start();
        }
        @JavascriptInterface public void cancelUpdate() { updateCancelled = true; }
        @JavascriptInterface public void installUpdate() {
            runOnUiThread(MainActivity.this::installUpdate);
        }

        @JavascriptInterface public void stopAdhan() {
            PrayerReceiver.stopAdhan(MainActivity.this);
        }
        @JavascriptInterface public boolean isAdhanPlaying() {
            return PrayerReceiver.isPlaying();
        }
        @JavascriptInterface public String adhanTitle() {
            return PrayerReceiver.currentTitle();
        }
        /** Plays the chosen adhan sound as a test only; saves nothing and
         *  does not touch scheduled prayer alarms. */
        @JavascriptInterface public boolean testAdhan(String sound) {
            if (PrayerReceiver.isPlaying()) return false;
            if (PlaybackService.isPlayingNow()) service(act(PlaybackService.PAUSE));
            Intent i = new Intent(MainActivity.this, AdhanService.class)
                    .setAction(AdhanService.ACTION_PLAY)
                    .putExtra("title", "تجربة صوت الأذان")
                    .putExtra("sound", sound == null || sound.isEmpty() ? "adhan" : sound)
                    .putExtra("test", true);
            try { service(i); return true; }
            catch (RuntimeException e) { return false; }
        }

        @JavascriptInterface public void requestNotifications() { requestNotificationPermission(); }
        @JavascriptInterface public void exitApp() { runOnUiThread(MainActivity.this::finish); }
    }

    private void doDownload(String urlStr, String reciter, int surah) {
        File dir = new File(getFilesDir(), "audio");
        if (!dir.exists()) dir.mkdirs();
        File out = PlaybackService.localFile(this, reciter, surah);
        File tmp = new File(dir, out.getName() + ".part");
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(20000); c.setReadTimeout(60000);
            long total = c.getContentLengthLong();
            try (InputStream in = c.getInputStream(); FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                long done = 0; int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    if (downloadCancelled) throw new Exception("cancelled");
                    fos.write(buf, 0, n); done += n;
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    if (pct != lastPct) {
                        lastPct = pct;
                        sendEvent("download", dlJson(reciter, surah, pct, false, ""));
                    }
                }
            }
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) throw new Exception("rename");
            sendEvent("download", dlJson(reciter, surah, 100, true, ""));
        } catch (Exception e) {
            if (tmp.exists()) tmp.delete();
            boolean cancelled = "cancelled".equals(e.getMessage());
            sendEvent("download", dlJson(reciter, surah, 0, false,
                    cancelled ? "cancelled" : "فشل التنزيل، تحقق من الاتصال"));
        }
    }

    private String dlJson(String reciter, int surah, int pct, boolean done, String error) {
        return "{\"reciter\":" + JSONObject.quote(reciter) + ",\"surah\":" + surah
                + ",\"pct\":" + pct + ",\"done\":" + done
                + ",\"error\":" + JSONObject.quote(error) + "}";
    }

    private void sendUpdate(long done, long total, boolean finished, String error) {
        int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
        sendEvent("updateDownload", "{\"pct\":" + pct + ",\"doneBytes\":" + done
                + ",\"totalBytes\":" + total + ",\"done\":" + finished
                + ",\"error\":" + JSONObject.quote(error) + "}");
    }

    private void doDownloadUpdate(String urlStr, long expected) {
        File out = UpdateFileProvider.updateFile(this);
        File dir = out.getParentFile();
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, "update.apk.part");
        HttpURLConnection c = null;
        try {
            URL url = new URL(urlStr);
            String host = url.getHost();
            if (!"https".equals(url.getProtocol())
                    || !(host.equals("github.com") || host.endsWith(".github.com")
                         || host.endsWith(".githubusercontent.com"))) {
                throw new Exception("badurl");
            }
            c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(20000); c.setReadTimeout(60000);
            c.setRequestProperty("User-Agent", "QuranAudioApp");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("http" + code);
            long total = c.getContentLengthLong();
            if (total <= 0) total = expected;
            long done = 0; int lastPct = -1; long lastAt = 0;
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) {
                    if (updateCancelled) throw new Exception("cancelled");
                    fos.write(buf, 0, n); done += n;
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    long now = System.currentTimeMillis();
                    if (pct != lastPct || now - lastAt > 500) {
                        lastPct = pct; lastAt = now;
                        sendUpdate(done, total, false, "");
                    }
                }
            }
            if (expected > 0 && done != expected) throw new Exception("size");
            if (done < 100000) throw new Exception("size");
            PackageInfo pi = getPackageManager().getPackageArchiveInfo(tmp.getPath(), 0);
            if (pi == null || !getPackageName().equals(pi.packageName)) {
                throw new Exception("package");
            }
            if (out.exists()) out.delete();
            if (!tmp.renameTo(out)) throw new Exception("rename");
            sendUpdate(done, total > 0 ? total : done, true, "");
        } catch (Exception e) {
            if (tmp.exists()) tmp.delete();
            String m = e.getMessage() == null ? "" : e.getMessage();
            String error;
            if ("cancelled".equals(m)) error = "cancelled";
            else if ("package".equals(m) || "size".equals(m))
                error = "الملف المنزّل غير سليم. حاول مرة أخرى.";
            else if ("badurl".equals(m))
                error = "رابط التحديث غير صالح.";
            else error = "فشل تنزيل التحديث. تحقق من الاتصال بالإنترنت وحاول مرة أخرى.";
            sendUpdate(0, expected, false, error);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void installUpdate() {
        File f = UpdateFileProvider.updateFile(this);
        PackageInfo pi = f.exists()
                ? getPackageManager().getPackageArchiveInfo(f.getPath(), 0) : null;
        if (pi == null || !getPackageName().equals(pi.packageName)) {
            sendEvent("updateInstall",
                    "{\"state\":\"error\",\"error\":\"ملف التحديث غير موجود أو غير سليم. نزّله مرة أخرى.\"}");
            return;
        }
        if (Build.VERSION.SDK_INT >= 26
                && !getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = true;
            sendEvent("updateInstall",
                    "{\"state\":\"permission\",\"error\":\"فعّل السماح بـ«التثبيت من هذا التطبيق» ثم ارجع، وسيبدأ التثبيت.\"}");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                pendingInstall = false;
                sendEvent("updateInstall",
                        "{\"state\":\"denied\",\"error\":\"تعذر فتح إعداد السماح بالتثبيت. فعّله من إعدادات الجهاز ثم حاول مرة أخرى.\"}");
            }
            return;
        }
        launchInstaller();
    }

    private void launchInstaller() {
        File f = UpdateFileProvider.updateFile(this);
        if (!f.exists()) {
            sendEvent("updateInstall",
                    "{\"state\":\"error\",\"error\":\"ملف التحديث غير موجود. نزّله مرة أخرى.\"}");
            return;
        }
        Uri uri = new Uri.Builder().scheme("content")
                .authority(UpdateFileProvider.AUTHORITY)
                .appendPath("update.apk").build();
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            sendEvent("updateInstall", "{\"state\":\"installing\",\"error\":\"\"}");
        } catch (Exception e) {
            sendEvent("updateInstall",
                    "{\"state\":\"error\",\"error\":\"تعذر فتح مثبّت النظام. حاول مرة أخرى.\"}");
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
    }

    private void requestLocation() {
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            return;
        }
        fetchLocation();
    }

    private void fetchLocation() {
        LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
        Location best = null;
        try {
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
        } catch (SecurityException ignored) {}
        if (best != null && System.currentTimeMillis() - best.getTime() < 3600_000L) {
            sendLocation(best);
            return;
        }
        String provider = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
        LocationListener listener = new LocationListener() {
            @Override public void onLocationChanged(Location loc) {
                lm.removeUpdates(this); sendLocation(loc);
            }
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
            @Override public void onStatusChanged(String p, int st, Bundle e) {}
        };
        try {
            lm.requestLocationUpdates(provider, 0, 0, listener, Looper.getMainLooper());
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                lm.removeUpdates(listener);
                sendEvent("locationError", "{}");
            }, 20000);
        } catch (Exception e) {
            sendEvent("locationError", "{}");
        }
    }

    private void sendLocation(Location l) {
        sendEvent("location", String.format(Locale.US,
                "{\"lat\":%.6f,\"lon\":%.6f}", l.getLatitude(), l.getLongitude()));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_LOCATION) {
            boolean granted = results.length > 0
                    && results[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) fetchLocation();
            else sendEvent("locationError", "{}");
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_SOUND && result == RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            String name = "صوت من الجهاز";
            try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0 && c.getString(idx) != null) name = c.getString(idx);
                }
            } catch (Exception ignored) {}
            sendEvent("soundPicked", "{\"uri\":" + JSONObject.quote(uri.toString())
                    + ",\"name\":" + JSONObject.quote(name) + "}");
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // Like an alarm clock: either volume key silences the adhan,
        // without changing the device volume.
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
                && PrayerReceiver.isPlaying()) {
            PrayerReceiver.stopAdhan(this);
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            webView.evaluateJavascript("window.appBack&&window.appBack()", null);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
