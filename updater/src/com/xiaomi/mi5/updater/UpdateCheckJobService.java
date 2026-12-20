package com.xiaomi.mi5.updater;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemProperties;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import app.seamlessupdate.client.R;

public class UpdateCheckJobService extends JobService {

    private static final int JOB_ID = 5001;
    private static final long CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final String CHANNEL_ID = "ota_updates";
    private static final int NOTIF_ID = 5002;
    private static final String PREFS_NAME = "updater_prefs";
    private static final String KEY_LAST_NOTIFIED_TAG = "last_notified_tag";

    public static void schedule(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) return;
        if (scheduler.getPendingJob(JOB_ID) != null) return;

        JobInfo job = new JobInfo.Builder(
                JOB_ID, new ComponentName(context, UpdateCheckJobService.class))
                .setPeriodic(CHECK_INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build();
        scheduler.schedule(job);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(UpdaterActivity.LATEST_RELEASE_URL).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "Mi5Updater/1.0");

                if (conn.getResponseCode() != 200) {
                    jobFinished(params, true);
                    return;
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                }

                JSONObject json = new JSONObject(baos.toString(StandardCharsets.UTF_8.name()));
                String tag = json.optString("tag_name", "");
                JSONArray assets = json.optJSONArray("assets");
                boolean hasOta = false;
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        if ("gemini-ota.zip".equals(assets.getJSONObject(i).optString("name"))) {
                            hasOta = true;
                            break;
                        }
                    }
                }

                String currentTag = SystemProperties.get("ro.gemini.release_tag", "");
                if (hasOta && !TextUtils.isEmpty(tag) && !tag.equals(currentTag)) {
                    Context dpContext = createDeviceProtectedStorageContext();
                    SharedPreferences prefs = dpContext.getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    String lastNotified = prefs.getString(KEY_LAST_NOTIFIED_TAG, "");
                    if (!tag.equals(lastNotified)) {
                        postNotification(tag);
                        prefs.edit().putString(KEY_LAST_NOTIFIED_TAG, tag).apply();
                    }
                }
                jobFinished(params, false);
            } catch (Exception e) {
                jobFinished(params, true);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    private void postNotification(String tag) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription(getString(R.string.notif_channel_desc));
        nm.createNotificationChannel(channel);

        Intent intent = new Intent(this, UpdaterActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(R.string.notif_update_title))
                .setContentText(getString(R.string.notif_update_text, tag))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();

        nm.notify(NOTIF_ID, notif);
    }
}
