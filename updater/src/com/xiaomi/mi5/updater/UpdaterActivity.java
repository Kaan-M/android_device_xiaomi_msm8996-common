package com.xiaomi.mi5.updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.RecoverySystem;
import android.os.SystemProperties;
import android.text.Html;
import android.text.Spanned;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.seamlessupdate.client.R;

public class UpdaterActivity extends Activity {

    static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/Kaan-M/grapheneos-17-xiaomi-gemini/releases/latest";
    private static final File OTA_DIR = new File("/data/ota_package");
    private static final File OTA_FILE = new File(OTA_DIR, "gemini-ota.zip");
    private static final File OTA_TMP_FILE = new File(OTA_DIR, "gemini-ota.zip.tmp");
    private static final Pattern SHA256_OTA_BEFORE_PATTERN = Pattern.compile(
            "([0-9a-fA-F]{64})\\s+gemini-ota\\.zip");
    private static final Pattern SHA256_OTA_AFTER_PATTERN = Pattern.compile(
            "gemini-ota\\.zip[^0-9a-fA-F]{1,12}([0-9a-fA-F]{64})");

    private TextView mCurrentVersionText;
    private TextView mBuildInfoText;
    private TextView mStatusText;
    private LinearLayout mChangelogCard;
    private TextView mChangelogHeader;
    private TextView mChangelogText;
    private ProgressBar mProgressBar;
    private Button mCheckButton;
    private Button mDownloadButton;
    private Button mCancelButton;
    private Button mInstallButton;
    private Button mDeleteButton;

    private final AtomicBoolean mBusy = new AtomicBoolean(false);
    private final AtomicBoolean mCancelDownload = new AtomicBoolean(false);

    private String mCurrentTag;
    private String mLatestTag;
    private String mLatestDownloadUrl;
    private long mLatestSizeBytes;
    private String mExpectedSha256;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        mCurrentTag = SystemProperties.get("ro.gemini.release_tag", "v17-CP2A.260605.016-r6");
        buildUi();
        refreshLocalState();
        UpdateCheckJobService.schedule(this);
        checkForUpdates();
    }

    private LinearLayout makeCard(float d, int gap) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * d);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16 * d);
        bg.setColor(0x14FFFFFF);
        bg.setStroke(Math.max(1, Math.round(1 * d)), 0x28FFFFFF);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = gap;
        card.setLayoutParams(lp);
        return card;
    }

    private void buildUi() {
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * d);
        int gap = Math.round(12 * d);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout statusCard = makeCard(d, gap);
        root.addView(statusCard);

        mCurrentVersionText = new TextView(this);
        mCurrentVersionText.setTextSize(18f);
        mCurrentVersionText.setTypeface(null, Typeface.BOLD);
        mCurrentVersionText.setText(getString(R.string.current_version_label, mCurrentTag));
        statusCard.addView(mCurrentVersionText);

        mBuildInfoText = new TextView(this);
        mBuildInfoText.setTextSize(13f);
        mBuildInfoText.setAlpha(0.75f);
        mBuildInfoText.setPadding(0, Math.round(4 * d), 0, gap);
        mBuildInfoText.setText(getString(
                R.string.build_date_label, Build.DISPLAY, Build.DEVICE));
        statusCard.addView(mBuildInfoText);

        mStatusText = new TextView(this);
        mStatusText.setTextSize(15f);
        mStatusText.setLineSpacing(0f, 1.2f);
        mStatusText.setPadding(0, Math.round(4 * d), 0, gap);
        mStatusText.setText(R.string.status_idle);
        statusCard.addView(mStatusText);

        mProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgressBar.setMax(100);
        mProgressBar.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pbLp.bottomMargin = gap;
        statusCard.addView(mProgressBar, pbLp);

        mCheckButton = makeButton(R.string.btn_check, v -> checkForUpdates());
        root.addView(mCheckButton);

        mDownloadButton = makeButton(R.string.btn_download, v -> downloadUpdate());
        mDownloadButton.setVisibility(View.GONE);
        root.addView(mDownloadButton);

        mCancelButton = makeButton(R.string.btn_cancel, v -> mCancelDownload.set(true));
        mCancelButton.setVisibility(View.GONE);
        root.addView(mCancelButton);

        mInstallButton = makeButton(R.string.btn_install, v -> confirmAndInstall());
        mInstallButton.setVisibility(View.GONE);
        root.addView(mInstallButton);

        mDeleteButton = makeButton(R.string.btn_delete_local, v -> deleteLocalPackage());
        mDeleteButton.setVisibility(View.GONE);
        root.addView(mDeleteButton);

        mChangelogCard = makeCard(d, gap);
        mChangelogCard.setVisibility(View.GONE);
        root.addView(mChangelogCard);

        mChangelogHeader = new TextView(this);
        mChangelogHeader.setText(R.string.changelog_title);
        mChangelogHeader.setTextSize(16f);
        mChangelogHeader.setTypeface(null, Typeface.BOLD);
        mChangelogHeader.setPadding(0, 0, 0, Math.round(8 * d));
        mChangelogCard.addView(mChangelogHeader);

        mChangelogText = new TextView(this);
        mChangelogText.setTextSize(14f);
        mChangelogText.setLineSpacing(0f, 1.25f);
        mChangelogCard.addView(mChangelogText);

        setContentView(scroll);
    }

    private Button makeButton(int textRes, View.OnClickListener listener) {
        float d = getResources().getDisplayMetrics().density;
        Button b = new Button(this);
        b.setText(textRes);
        b.setGravity(Gravity.CENTER);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = Math.round(10 * d);
        b.setLayoutParams(lp);
        return b;
    }

    private void refreshLocalState() {
        boolean hasLocal = OTA_FILE.exists() && OTA_FILE.length() > 1024 * 1024;
        mInstallButton.setVisibility(hasLocal ? View.VISIBLE : View.GONE);
        mDeleteButton.setVisibility(hasLocal ? View.VISIBLE : View.GONE);
        if (hasLocal && TextUtils.isEmpty(mLatestTag)) {
            long mb = OTA_FILE.length() / (1024L * 1024L);
            mStatusText.setText(getString(R.string.local_pkg_present, mb));
        }
    }

    private void deleteLocalPackage() {
        if (mBusy.get()) return;
        OTA_FILE.delete();
        OTA_TMP_FILE.delete();
        mStatusText.setText(R.string.status_idle);
        refreshLocalState();
    }

    private void checkForUpdates() {
        if (!mBusy.compareAndSet(false, true)) return;
        mCheckButton.setEnabled(false);
        mDownloadButton.setVisibility(View.GONE);
        mStatusText.setText(R.string.status_checking);

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(LATEST_RELEASE_URL).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "Mi5Updater/1.0");

                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IllegalStateException("HTTP " + code);
                }

                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                try (InputStream is = new BufferedInputStream(conn.getInputStream())) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                }

                JSONObject json = new JSONObject(
                        baos.toString(StandardCharsets.UTF_8.name()));
                String tag = json.optString("tag_name", "");
                String body = json.optString("body", "");
                JSONArray assets = json.optJSONArray("assets");

                String dlUrl = null;
                long dlSize = 0;
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if ("gemini-ota.zip".equals(a.optString("name"))) {
                            dlUrl = a.optString("browser_download_url", null);
                            dlSize = a.optLong("size", 0);
                            break;
                        }
                    }
                }

                String sha = parseSha256(body);

                final String fTag = tag;
                final String fBody = body;
                final String fUrl = dlUrl;
                final long fSize = dlSize;
                final String fSha = sha;

                runOnUiThread(() -> {
                    mLatestTag = fTag;
                    mLatestDownloadUrl = fUrl;
                    mLatestSizeBytes = fSize;
                    mExpectedSha256 = fSha;

                    if (!TextUtils.isEmpty(fBody)) {
                        mChangelogCard.setVisibility(View.VISIBLE);
                        mChangelogText.setText(formatMarkdown(fBody));
                    }

                    if (TextUtils.isEmpty(fUrl)) {
                        mStatusText.setText(getString(R.string.status_no_ota_asset, fTag));
                        mDownloadButton.setVisibility(View.GONE);
                    } else if (fTag.equals(mCurrentTag)) {
                        mStatusText.setText(getString(R.string.status_up_to_date, mCurrentTag));
                        mDownloadButton.setVisibility(View.GONE);
                    } else {
                        String sizeStr = fSize > 0
                                ? (fSize / (1024L * 1024L)) + " MB"
                                : "? MB";
                        mStatusText.setText(getString(
                                R.string.status_update_available, fTag, sizeStr));
                        mDownloadButton.setVisibility(View.VISIBLE);
                    }
                    refreshLocalState();
                });
            } catch (Exception e) {
                runOnUiThread(() -> mStatusText.setText(
                        getString(R.string.status_check_failed, e.getMessage())));
            } finally {
                if (conn != null) conn.disconnect();
                mBusy.set(false);
                runOnUiThread(() -> mCheckButton.setEnabled(true));
            }
        }).start();
    }

    private void downloadUpdate() {
        if (TextUtils.isEmpty(mLatestDownloadUrl)) return;
        if (!mBusy.compareAndSet(false, true)) return;

        mCancelDownload.set(false);
        mCheckButton.setEnabled(false);
        mDownloadButton.setEnabled(false);
        mInstallButton.setVisibility(View.GONE);
        mDeleteButton.setVisibility(View.GONE);
        mCancelButton.setVisibility(View.VISIBLE);
        mProgressBar.setVisibility(View.VISIBLE);
        mProgressBar.setIndeterminate(false);
        mProgressBar.setProgress(0);

        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                if (!OTA_DIR.exists()) {
                    OTA_DIR.mkdirs();
                }
                OTA_TMP_FILE.delete();

                conn = (HttpURLConnection) new URL(mLatestDownloadUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", "Mi5Updater/1.0");

                int code = conn.getResponseCode();
                if (code != 200) {
                    throw new IllegalStateException("HTTP " + code);
                }

                long total = conn.getContentLengthLong();
                if (total <= 0) total = mLatestSizeBytes;

                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long downloaded = 0;
                long lastUiUpdate = 0;

                try (InputStream in = new BufferedInputStream(conn.getInputStream());
                     FileOutputStream out = new FileOutputStream(OTA_TMP_FILE)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (mCancelDownload.get()) {
                            throw new InterruptedException("Cancelled");
                        }
                        out.write(buf, 0, n);
                        digest.update(buf, 0, n);
                        downloaded += n;

                        long now = System.currentTimeMillis();
                        if (now - lastUiUpdate >= 250) {
                            lastUiUpdate = now;
                            final long dNow = downloaded;
                            final long tNow = total;
                            final int pct = tNow > 0 ? (int) ((dNow * 100L) / tNow) : 0;
                            runOnUiThread(() -> {
                                mProgressBar.setProgress(pct);
                                mStatusText.setText(getString(
                                        R.string.status_downloading,
                                        mLatestTag != null ? mLatestTag : "OTA",
                                        pct,
                                        dNow / (1024L * 1024L),
                                        tNow > 0 ? tNow / (1024L * 1024L) : 0));
                            });
                        }
                    }
                    out.getFD().sync();
                }

                runOnUiThread(() -> {
                    mCancelButton.setVisibility(View.GONE);
                    mProgressBar.setIndeterminate(true);
                    mStatusText.setText(R.string.status_verifying);
                });

                String actualSha = bytesToHex(digest.digest());
                if (!TextUtils.isEmpty(mExpectedSha256)
                        && !mExpectedSha256.equalsIgnoreCase(actualSha)) {
                    throw new SecurityException("SHA-256 mismatch");
                }

                RecoverySystem.verifyPackage(OTA_TMP_FILE, progress -> runOnUiThread(() -> {
                    mProgressBar.setIndeterminate(false);
                    mProgressBar.setProgress(progress);
                }), null);

                OTA_FILE.delete();
                if (!OTA_TMP_FILE.renameTo(OTA_FILE)) {
                    throw new IllegalStateException("Failed to finalize gemini-ota.zip");
                }
                OTA_FILE.setReadable(true, false);

                runOnUiThread(() -> {
                    mProgressBar.setVisibility(View.GONE);
                    mStatusText.setText(getString(
                            R.string.status_ready_to_install,
                            mLatestTag != null ? mLatestTag : OTA_FILE.getName()));
                    refreshLocalState();
                });
            } catch (InterruptedException ie) {
                OTA_TMP_FILE.delete();
                runOnUiThread(() -> {
                    mProgressBar.setVisibility(View.GONE);
                    mStatusText.setText(R.string.status_download_cancelled);
                    refreshLocalState();
                });
            } catch (Exception e) {
                OTA_TMP_FILE.delete();
                runOnUiThread(() -> {
                    mProgressBar.setVisibility(View.GONE);
                    mStatusText.setText(getString(
                            R.string.status_download_failed, e.getMessage()));
                    refreshLocalState();
                });
            } finally {
                if (conn != null) conn.disconnect();
                mBusy.set(false);
                runOnUiThread(() -> {
                    mCancelButton.setVisibility(View.GONE);
                    mCheckButton.setEnabled(true);
                    mDownloadButton.setEnabled(true);
                });
            }
        }).start();
    }

    private void confirmAndInstall() {
        if (mBusy.get() || !OTA_FILE.exists()) return;
        String label = !TextUtils.isEmpty(mLatestTag) ? mLatestTag : OTA_FILE.getName();
        new AlertDialog.Builder(this)
                .setTitle(R.string.confirm_install_title)
                .setMessage(getString(R.string.confirm_install_msg, label))
                .setPositiveButton(R.string.confirm_install_ok, (d, w) -> startInstall())
                .setNegativeButton(R.string.confirm_install_cancel, null)
                .show();
    }

    private void startInstall() {
        if (!mBusy.compareAndSet(false, true)) return;
        mCheckButton.setEnabled(false);
        mDownloadButton.setEnabled(false);
        mInstallButton.setEnabled(false);
        mDeleteButton.setEnabled(false);
        mProgressBar.setVisibility(View.VISIBLE);
        mProgressBar.setIndeterminate(false);
        mProgressBar.setProgress(0);
        mStatusText.setText(getString(R.string.status_preparing_recovery, 0));

        new Thread(() -> {
            try {
                RecoverySystem.processPackage(this, OTA_FILE, progress -> runOnUiThread(() -> {
                    mProgressBar.setProgress(progress);
                    mStatusText.setText(getString(R.string.status_preparing_recovery, progress));
                }));
                runOnUiThread(() -> mStatusText.setText(R.string.status_rebooting));
                RecoverySystem.installPackage(this, OTA_FILE, true);
            } catch (Exception e) {
                runOnUiThread(() -> {
                    mProgressBar.setVisibility(View.GONE);
                    mStatusText.setText(getString(
                            R.string.status_install_failed, e.getMessage()));
                    mCheckButton.setEnabled(true);
                    mDownloadButton.setEnabled(true);
                    mInstallButton.setEnabled(true);
                    mDeleteButton.setEnabled(true);
                });
            } finally {
                mBusy.set(false);
            }
        }).start();
    }

    private static String parseSha256(String body) {
        if (TextUtils.isEmpty(body)) return null;
        Matcher m1 = SHA256_OTA_BEFORE_PATTERN.matcher(body);
        if (m1.find()) return m1.group(1).toLowerCase(Locale.US);
        Matcher m2 = SHA256_OTA_AFTER_PATTERN.matcher(body);
        if (m2.find()) return m2.group(1).toLowerCase(Locale.US);
        return null;
    }

    private static Spanned formatMarkdown(String md) {
        StringBuilder html = new StringBuilder();
        String[] lines = md.replace("\r\n", "\n").split("\n");
        boolean skipChecksumSection = false;
        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.matches("^#{1,6}\\s+.*SHA-256.*$")) {
                skipChecksumSection = true;
                continue;
            }
            if (skipChecksumSection) {
                if (trimmed.startsWith("#") || trimmed.startsWith(">")) {
                    skipChecksumSection = false;
                } else {
                    continue;
                }
            }
            if (trimmed.isEmpty()) {
                html.append("<br>");
                continue;
            }
            if (trimmed.startsWith("### ")) {
                html.append("<br><b>").append(inlineMd(trimmed.substring(4))).append("</b><br>");
            } else if (trimmed.startsWith("## ")) {
                html.append("<b>").append(inlineMd(trimmed.substring(3))).append("</b><br>");
            } else if (trimmed.startsWith("# ")) {
                html.append("<b>").append(inlineMd(trimmed.substring(2))).append("</b><br>");
            } else if (trimmed.startsWith("> ")) {
                html.append("<br><i>").append(inlineMd(trimmed.substring(2))).append("</i><br>");
            } else if (rawLine.startsWith("  - ") || rawLine.startsWith("  * ")) {
                html.append("&nbsp;&nbsp;&nbsp;&nbsp;&#9702; ")
                        .append(inlineMd(rawLine.trim().substring(2))).append("<br>");
            } else if (trimmed.startsWith("- ") || trimmed.startsWith("* ")) {
                html.append("&#8226; ").append(inlineMd(trimmed.substring(2))).append("<br>");
            } else {
                html.append(inlineMd(trimmed)).append("<br>");
            }
        }
        return Html.fromHtml(html.toString(), Html.FROM_HTML_MODE_COMPACT);
    }

    private static String inlineMd(String s) {
        String escaped = s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
        escaped = escaped.replaceAll("\\*\\*(.+?)\\*\\*", "<b>$1</b>");
        escaped = escaped.replaceAll("`([^`]+)`", "<tt>$1</tt>");
        return escaped;
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }
}
