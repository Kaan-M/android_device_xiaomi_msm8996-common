package com.xiaomi.mi5.updater;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IRecoverySystem;
import android.os.PowerManager;
import android.os.RecoverySystem;
import android.os.ServiceManager;
import android.os.SystemProperties;
import android.text.Html;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.method.LinkMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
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
import java.io.IOException;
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
    private static final Pattern RELEASE_REV_PATTERN = Pattern.compile(
            "^(.*)-r(\\d+)$");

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
    private final OtaDownloadService.Listener mDownloadListener = this::syncFromDownloadService;

    private String mCurrentTag;
    private String mLatestTag;
    private String mLatestDownloadUrl;
    private long mLatestSizeBytes;
    private String mExpectedSha256;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        mCurrentTag = SystemProperties.get("ro.gemini.release_tag", "v17-CP2A.260605.016-r18");
        buildUi();
        OtaDownloadService.cleanupInstalledPackage(this);
        refreshLocalState();
        UpdateCheckJobService.schedule(this);
        if (!OtaDownloadService.isActive()) {
            checkForUpdates();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        OtaDownloadService.setListener(mDownloadListener);
        syncFromDownloadService();
    }

    @Override
    protected void onStop() {
        OtaDownloadService.setListener(null);
        super.onStop();
    }

    private boolean isDarkTheme() {
        int nightMode = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return nightMode == Configuration.UI_MODE_NIGHT_YES;
    }

    private LinearLayout makeCard(float d, int gap, boolean dark) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(16 * d);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(16 * d);
        bg.setColor(dark ? 0xFF1F1F23 : 0xFFFFFFFF);
        bg.setStroke(Math.max(1, Math.round(1 * d)), dark ? 0xFF3A3A42 : 0xFFD4DAE3);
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
        boolean dark = isDarkTheme();

        int bgColor = dark ? 0xFF121215 : 0xFFF4F6F9;
        int primaryText = dark ? 0xFFF5F5F7 : 0xFF14171C;
        int secondaryText = dark ? 0xFFC8CCD4 : 0xFF454C59;
        int bodyText = dark ? 0xFFE6E8EE : 0xFF20242C;

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bgColor);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(true);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets sb = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(sb.left, sb.top, sb.right, sb.bottom);
            return insets;
        });

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView header = new TextView(this);
        header.setText(R.string.app_name);
        header.setTextSize(26f);
        header.setTextColor(primaryText);
        header.setTypeface(null, Typeface.BOLD);
        header.setPadding(0, Math.round(8 * d), 0, Math.round(16 * d));
        root.addView(header);

        LinearLayout statusCard = makeCard(d, gap, dark);
        root.addView(statusCard);

        mCurrentVersionText = new TextView(this);
        mCurrentVersionText.setTextSize(18f);
        mCurrentVersionText.setTextColor(primaryText);
        mCurrentVersionText.setTypeface(null, Typeface.BOLD);
        mCurrentVersionText.setText(getString(R.string.current_version_label, mCurrentTag));
        statusCard.addView(mCurrentVersionText);

        mBuildInfoText = new TextView(this);
        mBuildInfoText.setTextSize(13f);
        mBuildInfoText.setTextColor(secondaryText);
        mBuildInfoText.setPadding(0, Math.round(4 * d), 0, gap);
        mBuildInfoText.setText(getString(
                R.string.build_date_label, Build.DISPLAY, Build.DEVICE));
        statusCard.addView(mBuildInfoText);

        mStatusText = new TextView(this);
        mStatusText.setTextSize(15f);
        mStatusText.setTextColor(bodyText);
        mStatusText.setLineSpacing(0f, 1.25f);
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

        mCheckButton = makeButton(R.string.btn_check, true, dark, v -> checkForUpdates());
        root.addView(mCheckButton);

        mDownloadButton = makeButton(R.string.btn_download, true, dark, v -> downloadUpdate());
        mDownloadButton.setVisibility(View.GONE);
        root.addView(mDownloadButton);

        mCancelButton = makeButton(R.string.btn_cancel, false, dark, v -> OtaDownloadService.cancel());
        mCancelButton.setVisibility(View.GONE);
        root.addView(mCancelButton);

        mInstallButton = makeButton(R.string.btn_install, true, dark, v -> confirmAndInstall());
        mInstallButton.setVisibility(View.GONE);
        root.addView(mInstallButton);

        mDeleteButton = makeButton(R.string.btn_delete_local, false, dark, v -> deleteLocalPackage());
        mDeleteButton.setVisibility(View.GONE);
        root.addView(mDeleteButton);

        mChangelogCard = makeCard(d, gap, dark);
        mChangelogCard.setVisibility(View.GONE);
        root.addView(mChangelogCard);

        mChangelogHeader = new TextView(this);
        mChangelogHeader.setText(R.string.changelog_title);
        mChangelogHeader.setTextSize(16f);
        mChangelogHeader.setTextColor(primaryText);
        mChangelogHeader.setTypeface(null, Typeface.BOLD);
        mChangelogHeader.setPadding(0, 0, 0, Math.round(8 * d));
        mChangelogCard.addView(mChangelogHeader);

        mChangelogText = new TextView(this);
        mChangelogText.setTextSize(14f);
        mChangelogText.setTextColor(bodyText);
        mChangelogText.setLinkTextColor(dark ? 0xFF8AB4F8 : 0xFF1A73E8);
        mChangelogText.setMovementMethod(LinkMovementMethod.getInstance());
        mChangelogText.setLineSpacing(0f, 1.3f);
        mChangelogCard.addView(mChangelogText);

        setContentView(scroll);
    }

    private Button makeButton(int textRes, boolean primary, boolean dark,
            View.OnClickListener listener) {
        float d = getResources().getDisplayMetrics().density;
        Button b = new Button(this);
        b.setText(textRes);
        b.setAllCaps(false);
        b.setTextSize(15f);
        b.setTypeface(null, Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        int hPad = Math.round(16 * d);
        int vPad = Math.round(12 * d);
        b.setPadding(hPad, vPad, hPad, vPad);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(12 * d);
        if (primary) {
            bg.setColor(dark ? 0xFF3B7DDD : 0xFF1A73E8);
            b.setTextColor(0xFFFFFFFF);
        } else {
            bg.setColor(dark ? 0xFF2B2B32 : 0xFFE6EAF0);
            bg.setStroke(Math.max(1, Math.round(1 * d)), dark ? 0xFF4B4B57 : 0xFFC5CDD8);
            b.setTextColor(dark ? 0xFFF2F2F5 : 0xFF181C24);
        }
        b.setBackground(bg);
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
        OtaDownloadService.clearDownloadedTag(this);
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
                    } else if (!isNewerTag(fTag, mCurrentTag)) {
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

    private void syncFromDownloadService() {
        OtaDownloadService.State state = OtaDownloadService.sState;
        if (state == OtaDownloadService.State.DOWNLOADING) {
            mCheckButton.setEnabled(false);
            mDownloadButton.setEnabled(false);
            mInstallButton.setVisibility(View.GONE);
            mDeleteButton.setVisibility(View.GONE);
            mCancelButton.setVisibility(View.VISIBLE);
            mProgressBar.setVisibility(View.VISIBLE);
            mProgressBar.setIndeterminate(false);
            mProgressBar.setProgress(OtaDownloadService.sPercent);
            mStatusText.setText(getString(
                    R.string.status_downloading,
                    OtaDownloadService.sTag,
                    OtaDownloadService.sPercent,
                    OtaDownloadService.sDownloadedMb,
                    OtaDownloadService.sTotalMb));
        } else if (state == OtaDownloadService.State.VERIFYING) {
            mCheckButton.setEnabled(false);
            mDownloadButton.setEnabled(false);
            mInstallButton.setVisibility(View.GONE);
            mDeleteButton.setVisibility(View.GONE);
            mCancelButton.setVisibility(View.GONE);
            mProgressBar.setVisibility(View.VISIBLE);
            if (OtaDownloadService.sPercent > 0) {
                mProgressBar.setIndeterminate(false);
                mProgressBar.setProgress(OtaDownloadService.sPercent);
            } else {
                mProgressBar.setIndeterminate(true);
            }
            mStatusText.setText(R.string.status_verifying);
        } else if (state == OtaDownloadService.State.READY) {
            mCancelButton.setVisibility(View.GONE);
            mProgressBar.setVisibility(View.GONE);
            mCheckButton.setEnabled(true);
            mDownloadButton.setEnabled(true);
            mStatusText.setText(getString(R.string.status_ready_to_install, OtaDownloadService.sTag));
            refreshLocalState();
        } else if (state == OtaDownloadService.State.CANCELLED) {
            mCancelButton.setVisibility(View.GONE);
            mProgressBar.setVisibility(View.GONE);
            mCheckButton.setEnabled(true);
            mDownloadButton.setEnabled(true);
            mStatusText.setText(R.string.status_download_cancelled);
            refreshLocalState();
        } else if (state == OtaDownloadService.State.FAILED) {
            mCancelButton.setVisibility(View.GONE);
            mProgressBar.setVisibility(View.GONE);
            mCheckButton.setEnabled(true);
            mDownloadButton.setEnabled(true);
            mStatusText.setText(getString(
                    R.string.status_download_failed, OtaDownloadService.sErrorMessage));
            refreshLocalState();
        }
    }

    private void downloadUpdate() {
        if (TextUtils.isEmpty(mLatestDownloadUrl) || mBusy.get() || OtaDownloadService.isActive()) {
            return;
        }
        OtaDownloadService.startDownload(
                this, mLatestTag, mLatestDownloadUrl, mLatestSizeBytes, mExpectedSha256);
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
                // Re-verify on-disk OTA package signature before uncrypt/reboot.
                RecoverySystem.verifyPackage(OTA_FILE, null, null);
                IRecoverySystem rs = IRecoverySystem.Stub.asInterface(
                        ServiceManager.getService(Context.RECOVERY_SERVICE));
                if (rs == null) {
                    throw new IOException("Recovery service unavailable");
                }
                if (!rs.allocateSpaceForUpdate(OTA_FILE.getCanonicalPath())) {
                    throw new IOException("Failed to allocate space for update "
                            + OTA_FILE.getAbsolutePath());
                }
                RecoverySystem.processPackage(this, OTA_FILE, progress -> runOnUiThread(() -> {
                    mProgressBar.setProgress(progress);
                    mStatusText.setText(getString(R.string.status_preparing_recovery, progress));
                }));
                runOnUiThread(() -> mStatusText.setText(R.string.status_rebooting));
                String command = "--update_package=@/cache/recovery/block.map\n"
                        + "--locale=" + Locale.getDefault().toLanguageTag() + "\n";
                if (!rs.setupBcb(command)) {
                    throw new IOException("Setup BCB failed");
                }
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                pm.reboot(PowerManager.REBOOT_RECOVERY_UPDATE);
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

    static boolean isNewerTag(String remoteTag, String currentTag) {
        if (TextUtils.isEmpty(remoteTag) || remoteTag.equals(currentTag)) {
            return false;
        }
        if (TextUtils.isEmpty(currentTag)) {
            return true;
        }
        Matcher rm = RELEASE_REV_PATTERN.matcher(remoteTag);
        Matcher cm = RELEASE_REV_PATTERN.matcher(currentTag);
        if (rm.matches() && cm.matches() && rm.group(1).equals(cm.group(1))) {
            try {
                return Integer.parseInt(rm.group(2)) > Integer.parseInt(cm.group(2));
            } catch (NumberFormatException ignored) {
                return !remoteTag.equals(currentTag);
            }
        }
        return true;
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
        boolean inCodeBlock = false;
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
            if (trimmed.startsWith("```")) {
                inCodeBlock = !inCodeBlock;
                if (!inCodeBlock) {
                    html.append("<br>");
                }
                continue;
            }
            if (inCodeBlock) {
                String codeEsc = rawLine.replace("&", "&amp;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;")
                        .replace(" ", "&nbsp;");
                html.append("&nbsp;&nbsp;<tt>").append(codeEsc).append("</tt><br>");
                continue;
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
                String quote = trimmed.substring(2).trim();
                if (quote.equals("[!IMPORTANT]")) {
                    html.append("<br><b>Important:</b><br>");
                } else if (quote.equals("[!WARNING]")) {
                    html.append("<br><b>Warning:</b><br>");
                } else if (quote.equals("[!NOTE]")) {
                    html.append("<br><b>Note:</b><br>");
                } else if (quote.equals("[!CAUTION]")) {
                    html.append("<br><b>Caution:</b><br>");
                } else {
                    html.append("<i>").append(inlineMd(quote)).append("</i><br>");
                }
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
        escaped = escaped.replaceAll("\\[([^\\]]+)\\]\\((https?://[^\\s)]+)\\)",
                "<a href=\"$2\">$1</a>");
        escaped = escaped.replaceAll("\\*\\*(.+?)\\*\\*", "<b>$1</b>");
        escaped = escaped.replaceAll("(?<!\\*)\\*([^*]+)\\*(?!\\*)", "<i>$1</i>");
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
