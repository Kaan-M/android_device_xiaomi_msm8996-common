package com.xiaomi.mi5.updater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.RecoverySystem;
import android.os.SystemProperties;
import android.text.TextUtils;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import app.seamlessupdate.client.R;

public class OtaDownloadService extends Service {

    public enum State {
        IDLE, DOWNLOADING, VERIFYING, READY, CANCELLED, FAILED
    }

    public interface Listener {
        void onStateChanged();
    }

    static final File OTA_DIR = new File("/data/ota_package");
    static final File OTA_FILE = new File(OTA_DIR, "gemini-ota.zip");
    static final File OTA_TMP_FILE = new File(OTA_DIR, "gemini-ota.zip.tmp");

    private static final String EXTRA_TAG = "tag";
    private static final String EXTRA_URL = "url";
    private static final String EXTRA_SIZE = "size";
    private static final String EXTRA_SHA256 = "sha256";
    private static final String ALLOWED_URL_PREFIX =
            "https://github.com/Kaan-M/grapheneos-17-xiaomi-gemini/";
    private static final String CHANNEL_ID = "ota_progress";
    private static final String PREFS_NAME = "updater_prefs";
    private static final String KEY_DOWNLOADED_TAG = "downloaded_ota_tag";
    private static final int NOTIF_PROGRESS_ID = 5010;
    private static final int NOTIF_DONE_ID = 5011;

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean CANCEL_FLAG = new AtomicBoolean(false);
    private static final AtomicBoolean RUNNING_FLAG = new AtomicBoolean(false);

    public static volatile State sState = State.IDLE;
    public static volatile String sTag = "";
    public static volatile int sPercent = 0;
    public static volatile long sDownloadedMb = 0;
    public static volatile long sTotalMb = 0;
    public static volatile String sErrorMessage = "";
    private static volatile Listener sListener = null;

    public static void setListener(Listener listener) {
        sListener = listener;
    }

    public static boolean isActive() {
        return RUNNING_FLAG.get();
    }

    public static void cancel() {
        CANCEL_FLAG.set(true);
    }

    public static void cleanupInstalledPackage(Context context) {
        if (isActive()) return;
        if (OTA_TMP_FILE.exists()) {
            OTA_TMP_FILE.delete();
        }
        Context dpContext = context.createDeviceProtectedStorageContext();
        SharedPreferences prefs = dpContext.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String downloadedTag = prefs.getString(KEY_DOWNLOADED_TAG, "");
        String currentTag = SystemProperties.get("ro.gemini.release_tag", "");
        if (OTA_FILE.exists() && !TextUtils.isEmpty(currentTag) && currentTag.equals(downloadedTag)) {
            OTA_FILE.delete();
            prefs.edit().remove(KEY_DOWNLOADED_TAG).apply();
        }
    }

    public static void clearDownloadedTag(Context context) {
        Context dpContext = context.createDeviceProtectedStorageContext();
        SharedPreferences prefs = dpContext.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().remove(KEY_DOWNLOADED_TAG).apply();
    }

    public static void startDownload(
            Context context, String tag, String url, long sizeBytes, String expectedSha256) {
        if (TextUtils.isEmpty(url)) return;
        Intent intent = new Intent(context, OtaDownloadService.class);
        intent.putExtra(EXTRA_TAG, tag != null ? tag : "");
        intent.putExtra(EXTRA_URL, url);
        intent.putExtra(EXTRA_SIZE, sizeBytes);
        intent.putExtra(EXTRA_SHA256, expectedSha256 != null ? expectedSha256 : "");
        context.startForegroundService(intent);
    }

    private static void notifyListener() {
        Listener l = sListener;
        if (l != null) {
            MAIN_HANDLER.post(l::onStateChanged);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || !RUNNING_FLAG.compareAndSet(false, true)) {
            return START_NOT_STICKY;
        }

        final String tag = intent.getStringExtra(EXTRA_TAG);
        final String url = intent.getStringExtra(EXTRA_URL);
        final long sizeBytes = intent.getLongExtra(EXTRA_SIZE, 0L);
        final String expectedSha = intent.getStringExtra(EXTRA_SHA256);

        CANCEL_FLAG.set(false);
        sTag = !TextUtils.isEmpty(tag) ? tag : "OTA";
        sPercent = 0;
        sDownloadedMb = 0;
        sTotalMb = sizeBytes > 0 ? sizeBytes / (1024L * 1024L) : 0;
        sErrorMessage = "";
        sState = State.DOWNLOADING;

        ensureChannel();
        startForeground(
                NOTIF_PROGRESS_ID,
                buildProgressNotification(getString(R.string.status_downloading, sTag, 0, 0L, sTotalMb), 0, false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        notifyListener();

        new Thread(() -> runDownload(url, sizeBytes, expectedSha)).start();
        return START_NOT_STICKY;
    }

    private void runDownload(String dlUrl, long sizeBytes, String expectedSha) {
        HttpURLConnection conn = null;
        PowerManager.WakeLock wakeLock = null;
        try {
            if (TextUtils.isEmpty(dlUrl) || !dlUrl.startsWith(ALLOWED_URL_PREFIX)) {
                throw new SecurityException("Untrusted OTA download URL");
            }
            if (TextUtils.isEmpty(expectedSha) || !expectedSha.matches("^[0-9a-fA-F]{64}$")) {
                throw new SecurityException("Missing SHA-256 checksum in release metadata");
            }

            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Mi5Updater:OtaDownload");
                wakeLock.acquire(60L * 60L * 1000L);
            }

            if (!OTA_DIR.exists()) {
                OTA_DIR.mkdirs();
            }
            OTA_TMP_FILE.delete();

            conn = (HttpURLConnection) new URL(dlUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "Mi5Updater/1.0");

            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            if (!"https".equalsIgnoreCase(conn.getURL().getProtocol())) {
                throw new SecurityException("Non-HTTPS redirect blocked");
            }

            long total = conn.getContentLengthLong();
            if (total <= 0) total = sizeBytes;
            sTotalMb = total > 0 ? total / (1024L * 1024L) : 0;

            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long downloaded = 0;
            long lastUpdate = 0;

            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream out = new FileOutputStream(OTA_TMP_FILE)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (CANCEL_FLAG.get()) {
                        throw new InterruptedException("Cancelled");
                    }
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    downloaded += n;

                    long now = System.currentTimeMillis();
                    if (now - lastUpdate >= 350) {
                        lastUpdate = now;
                        sDownloadedMb = downloaded / (1024L * 1024L);
                        sPercent = total > 0 ? (int) ((downloaded * 100L) / total) : 0;
                        updateProgressNotification(
                                getString(R.string.status_downloading, sTag, sPercent, sDownloadedMb, sTotalMb),
                                sPercent, false);
                        notifyListener();
                    }
                }
                out.getFD().sync();
            }

            sState = State.VERIFYING;
            sPercent = 0;
            updateProgressNotification(getString(R.string.status_verifying), 0, true);
            notifyListener();

            String actualSha = bytesToHex(digest.digest());
            if (TextUtils.isEmpty(expectedSha) || !expectedSha.equalsIgnoreCase(actualSha)) {
                throw new SecurityException("SHA-256 mismatch");
            }

            RecoverySystem.verifyPackage(OTA_TMP_FILE, progress -> {
                sPercent = progress;
                updateProgressNotification(getString(R.string.status_verifying), progress, false);
                notifyListener();
            }, null);

            OTA_FILE.delete();
            if (!OTA_TMP_FILE.renameTo(OTA_FILE)) {
                throw new IllegalStateException("Failed to finalize gemini-ota.zip");
            }
            OTA_FILE.setReadable(true, false);

            SharedPreferences prefs = createDeviceProtectedStorageContext()
                    .getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            prefs.edit().putString(KEY_DOWNLOADED_TAG, sTag).apply();

            sState = State.READY;
            sPercent = 100;
            notifyListener();
            postDoneNotification(getString(R.string.status_ready_to_install, sTag));
        } catch (InterruptedException ie) {
            OTA_TMP_FILE.delete();
            sState = State.CANCELLED;
            notifyListener();
        } catch (Exception e) {
            OTA_TMP_FILE.delete();
            sState = State.FAILED;
            sErrorMessage = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            notifyListener();
            postDoneNotification(getString(R.string.status_download_failed, sErrorMessage));
        } finally {
            if (conn != null) conn.disconnect();
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            RUNNING_FLAG.set(false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void ensureChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, getString(R.string.notif_progress_channel_name), NotificationManager.IMPORTANCE_LOW);
        nm.createNotificationChannel(ch);
    }

    private Notification buildProgressNotification(String text, int pct, boolean indeterminate) {
        Intent intent = new Intent(this, UpdaterActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(getString(R.string.notif_progress_title, sTag))
                .setContentText(text)
                .setProgress(100, pct, indeterminate)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
    }

    private void updateProgressNotification(String text, int pct, boolean indeterminate) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_PROGRESS_ID, buildProgressNotification(text, pct, indeterminate));
        }
    }

    private void postDoneNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        Intent intent = new Intent(this, UpdaterActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(R.string.notif_progress_title, sTag))
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build();
        nm.notify(NOTIF_DONE_ID, n);
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }
}
