package com.flycast.emulator;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.util.Log;

import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * XD VMU-3 Fix 12 (vc27): in-app update check. Fix 13 (vc28):
 * dotted public release tags recognized alongside build numbers.
 * Fix 14 (vc29): Download installs in-app instead of opening the
 * browser (see the Fix 14 paragraph below).
 *
 * Xue's standing rule (2026-12-25): every build carries an update
 * check against its GitHub repo BEFORE it is published there. Once
 * per process, shortly after launch, this quietly asks GitHub for
 * the latest release of TheXeffect/xd, compares its version against
 * the installed build, and — only when the release is strictly
 * newer — shows ONE prompt: "there's an update, do you want to
 * download?" with Download / Later. "Later" (or dismissing the
 * prompt) remembers that version and never nags for it again; a
 * still-newer release may prompt again.
 *
 * The pattern follows the XW/XC vc28 checker. XD's version line
 * is "XD-VMU3-vNN" (versionName) over a climbing versionCode, so
 * vc27 compared both sides by build number — the trailing "vNN"
 * of the installed versionName (falling back to versionCode)
 * against the last "vNN"/number in the release tag.
 *
 * Fix 13 (vc28) comparison logic — exactly what shipped: Xue
 * confirmed the public 1.0-at-upload rule covers XD too, and his
 * test loop is "report bug → fix → push to GitHub → the in-app
 * prompt proves the update path", so the checker now understands
 * BOTH tag styles a release of TheXeffect/xd may carry:
 *
 *   1. Dotted public tags ("1.0", "v1.0", "1.1", "1.0.1"): the
 *      tag is parsed as a dotted version (one optional leading
 *      "v", then digits.digits[.digits…] — a bare single number
 *      is NOT dotted, it is a build number). If the installed
 *      build also carries a dotted versionName, the two are
 *      compared component-wise (missing components count as 0)
 *      and that comparison alone decides. If the installed build
 *      has NO dotted version — true for every "XD-VMU3-vNN"
 *      build, which all predate public versioning — ANY dotted
 *      release tag counts as newer. That is deliberate: the
 *      first public release (tagged "1.0") must prompt on the
 *      installed vc28 so Xue can watch the prompt work.
 *   2. Build-number tags ("v29", "XD-VMU3-v29", "29"): compared
 *      by build number exactly as vc27 did — strictly greater
 *      than the installed build number prompts.
 *
 * A release is "newer" when the applicable comparison above says
 * so; an unparsable tag is not a release this checker can see and
 * stays silent. "Later" remembers the release under a kind key
 * ("d:1.0" for dotted, "b:29" for build-number); a later release
 * of the SAME kind prompts again only when it is strictly newer
 * than the remembered one, and a release of the OTHER kind always
 * gets its one prompt (the kinds are not on one scale — that is
 * what lets the first dotted public release prompt even if a
 * build-number release was dismissed before it). A dismissed
 * value stored by vc27 (a raw tag label) is read back as its
 * build-number key.
 *
 * Fix 14 (vc29) download behavior — the only change from vc28:
 * Xue's complaint after the first end-to-end update test (vc28's
 * prompt fired on his published 1.0 release, but tapping Download
 * sent him to the GitHub website): "Why didn't it just install it
 * within the app?" So Download now downloads the release's APK
 * asset inside the app, in the background, behind a simple
 * "Downloading update…" progress dialog, and hands the finished
 * file to the Android system installer via the app's FileProvider
 * (authority "<package>.provider", paths in provider_paths.xml;
 * the APK lands in the app cache dir). The browser does NOT open
 * on the happy path. If the user has not granted "install unknown
 * apps", the system installer itself shows that prompt — nothing
 * special is needed here. Any failure (network, HTTP error, no
 * installer activity, FileProvider problem) falls back to exactly
 * vc28's behavior: open the download URL in the browser. Cancelling
 * the progress dialog aborts the download quietly — no browser, no
 * dismissal recorded.
 *
 * Everything about the check is fail-silent by design: offline, the
 * repo or release not existing yet (true today — TheXeffect/xd has
 * not been created), an unparsable tag, a missing APK asset, or any
 * other error leaves the app behaving exactly as it did before this
 * checker existed. No spinners, no error UI.
 *
 * Fix 15 (vc30) — the update prompt looped. Xue published release
 * 1.1 (the vc29 APK), updated in-app, and later launches kept
 * prompting for 1.1. Root cause: the Fix 13 rule above. The
 * installed versionName ("XD-VMU3-v29") carries NO dotted version,
 * so ANY dotted tag counted as newer — including the tag of the
 * very release the installed build came from. Installing the
 * update could never satisfy the check. Two-part fix:
 *   1. The build's own public release version is baked in as
 *      PUBLIC_VERSION ("1.2" for vc30; vc28 shipped as 1.0, vc29
 *      as 1.1). When the installed versionName has no dotted
 *      version, the dotted comparison now runs against
 *      PUBLIC_VERSION instead of treating every dotted tag as
 *      newer: tag 1.1 and 1.2 do not prompt on vc30, tag 1.3
 *      does. The build-number tag path is unchanged.
 *   2. Belt-and-braces: when an in-app download completes and is
 *      handed to the installer, that release's kind key (e.g.
 *      "d:1.1") is written to the same dismissal memory "Later"
 *      uses, so a downloaded release can never prompt again on
 *      this build even if its tag and this build's baked version
 *      disagree (a re-posted or mis-tagged release).
 */
public final class UpdateChecker {
    private static final String TAG = "XD-UpdateCheck";
    private static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/TheXeffect/xd/releases/latest";
    private static final String PREFS_NAME = "update_checker";
    private static final String KEY_DISMISSED_VERSION = "dismissed_version";
    // Fix 15: this build's own public release version (vc28 shipped
    // as 1.0, vc29 as 1.1, vc30 as 1.2, this build — vc31 — as 1.3).
    // The installed versionName ("XD-VMU3-vNN") carries no dotted
    // version, so the dotted comparison uses this baked value —
    // see the class doc for the prompt loop it fixes. Bump this
    // with every release.
    private static final String PUBLIC_VERSION = "1.3";
    private static final int[] PUBLIC_VERSION_DOTTED =
            parseDottedVersion(PUBLIC_VERSION);
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 10_000;

    // One check per process is enough.
    private static final java.util.concurrent.atomic.AtomicBoolean checkStarted =
            new java.util.concurrent.atomic.AtomicBoolean();

    private UpdateChecker() {
    }

    public static void checkForUpdate(final Activity activity) {
        if (!checkStarted.compareAndSet(false, true))
            return;
        final Context appContext = activity.getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String[] update = fetchLatestRelease(appContext);
                    if (update == null)
                        return;
                    final String versionLabel = update[0];
                    final String downloadUrl = update[1];
                    final String releaseKey = update[2];
                    SharedPreferences prefs = appContext.getSharedPreferences(
                            PREFS_NAME, Context.MODE_PRIVATE);
                    String dismissed = prefs.getString(KEY_DISMISSED_VERSION, null);
                    if (dismissed != null && dismissedCovers(dismissed, releaseKey))
                        return;
                    activity.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            if (!activity.isFinishing() && !activity.isDestroyed())
                                showUpdatePrompt(activity, versionLabel,
                                        downloadUrl, releaseKey);
                        }
                    });
                } catch (Throwable t) {
                    // Silent by design — see the class doc.
                    Log.i(TAG, "check skipped: " + t.getMessage());
                }
            }
        }, "XD-UpdateCheck").start();
    }

    /**
     * Returns {version label, APK download URL, release kind key}
     * when the latest release is newer than the installed build,
     * else null. The comparison is ReleaseVersion.isNewerThan —
     * see the class doc for the exact rules.
     */
    private static String[] fetchLatestRelease(Context context) throws Exception {
        Integer installed = installedBuildNumber(context);
        int[] installedDotted = installedDottedVersion(context);
        // Fix 15: the "XD-VMU3-vNN" versionName has no dotted
        // version — fall back to the baked PUBLIC_VERSION so a
        // dotted release tag is compared against the public
        // release THIS build shipped as, not treated as newer
        // just for being dotted (the vc29/1.1 prompt loop).
        if (installedDotted == null)
            installedDotted = PUBLIC_VERSION_DOTTED;
        if (installed == null && installedDotted == null)
            return null;
        HttpURLConnection connection =
                (HttpURLConnection) new URL(LATEST_RELEASE_URL).openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "XD-UpdateCheck");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
                return null;
            StringBuilder body = new StringBuilder();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), "UTF-8"));
            try {
                String line;
                while ((line = reader.readLine()) != null)
                    body.append(line);
            } finally {
                reader.close();
            }
            JSONObject json = new JSONObject(body.toString());
            String tag = json.optString("tag_name", "");
            ReleaseVersion release = ReleaseVersion.parse(tag);
            if (release == null || !release.isNewerThan(installed, installedDotted))
                return null;
            JSONArray assets = json.optJSONArray("assets");
            if (assets == null)
                return null;
            String fallbackUrl = null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null)
                    continue;
                String name = asset.optString("name", "");
                String url = asset.optString("browser_download_url", "");
                if (url.isEmpty() || !name.toLowerCase().endsWith(".apk"))
                    continue;
                if (name.startsWith("XD"))
                    return new String[] { tag, url, release.key() };
                if (fallbackUrl == null)
                    fallbackUrl = url;
            }
            return fallbackUrl != null
                    ? new String[] { tag, fallbackUrl, release.key() } : null;
        } finally {
            connection.disconnect();
        }
    }

    /** Installed build number: the trailing "vNN" of versionName
     * ("XD-VMU3-v27" -> 27), falling back to versionCode. */
    private static Integer installedBuildNumber(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            Integer fromName = parseBuildNumber(info.versionName);
            if (fromName != null)
                return fromName;
            return info.versionCode;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Extracts a build number from a version string: the number after
     * the LAST "v" that is followed by digits ("XD-VMU3-v28" -> 28,
     * "v28" -> 28); a bare all-digit string is itself. Anything else
     * (e.g. a dotted public version with no v-number) yields null
     * from THIS parser — the dotted parser above handles those.
     */
    static Integer parseBuildNumber(String raw) {
        if (raw == null)
            return null;
        String s = raw.trim();
        if (s.matches("\\d+"))
            return Integer.valueOf(s);
        Matcher m = Pattern.compile("v(\\d+)").matcher(s);
        Integer found = null;
        while (m.find())
            found = Integer.valueOf(m.group(1));
        return found;
    }

    /** Installed dotted public version: the versionName parsed as
     * a dotted version ("1.0" -> [1, 0]); null for the "XD-VMU3-vNN"
     * line, which carries no dotted version. */
    private static int[] installedDottedVersion(Context context) {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return parseDottedVersion(info.versionName);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Parses a dotted public version: one optional leading "v"/"V",
     * then digits.digits[.digits…] ("1.0" -> [1, 0], "v1.0.1" ->
     * [1, 0, 1]). A bare single number ("28") is NOT dotted — it is
     * a build number — and anything else yields null.
     */
    static int[] parseDottedVersion(String raw) {
        if (raw == null)
            return null;
        String s = raw.trim();
        if (s.startsWith("v") || s.startsWith("V"))
            s = s.substring(1);
        if (!s.matches("\\d+\\.\\d+(\\.\\d+)*"))
            return null;
        String[] parts = s.split("\\.");
        int[] out = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++)
                out[i] = Integer.parseInt(parts[i]);
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    /** Component-wise dotted comparison; missing components are 0. */
    static int compareDotted(int[] a, int[] b) {
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y)
                return x < y ? -1 : 1;
        }
        return 0;
    }

    private static String joinDotted(int[] v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) {
            if (i > 0)
                sb.append('.');
            sb.append(v[i]);
        }
        return sb.toString();
    }

    /**
     * A release tag read both ways: its dotted public version (if
     * it has one) and its build number (if it has one). The rules
     * in the class doc live in isNewerThan; key() is the identity
     * the dismissal memory compares.
     */
    static final class ReleaseVersion {
        final int[] dotted;   // null unless the tag is a dotted version
        final Integer build;  // null unless the tag carries a vNN/number

        private ReleaseVersion(int[] dotted, Integer build) {
            this.dotted = dotted;
            this.build = build;
        }

        static ReleaseVersion parse(String tag) {
            int[] dotted = parseDottedVersion(tag);
            Integer build = parseBuildNumber(tag);
            if (dotted == null && build == null)
                return null;
            return new ReleaseVersion(dotted, build);
        }

        boolean isNewerThan(Integer installedBuild, int[] installedDotted) {
            if (dotted != null) {
                // Both sides dotted: the dotted comparison alone
                // decides. Since Fix 15 the caller passes the
                // baked PUBLIC_VERSION when the versionName has
                // no dotted version, so the null case is only a
                // formality (Fix 13 treated it as always-newer —
                // that was the prompt loop; see the class doc).
                return installedDotted == null
                        || compareDotted(dotted, installedDotted) > 0;
            }
            return build != null && installedBuild != null
                    && build > installedBuild;
        }

        /** "d:1.0" for a dotted release, "b:29" for a build-number one. */
        String key() {
            return dotted != null ? "d:" + joinDotted(dotted) : "b:" + build;
        }
    }

    /**
     * True when the remembered dismissal already covers this
     * release: same kind (dotted vs build-number) and the
     * remembered one is the same or newer. A vc27-era stored value
     * is a raw tag label, read back as its build-number key.
     * Different kinds never cover each other (see the class doc).
     */
    private static boolean dismissedCovers(String dismissedStored, String candidateKey) {
        String dismissedKey = dismissedStored;
        if (!dismissedKey.startsWith("d:") && !dismissedKey.startsWith("b:")) {
            Integer b = parseBuildNumber(dismissedKey);
            if (b == null)
                return false;
            dismissedKey = "b:" + b;
        }
        if (dismissedKey.charAt(0) != candidateKey.charAt(0))
            return false;
        if (dismissedKey.startsWith("d:")) {
            int[] d = parseDottedVersion(dismissedKey.substring(2));
            int[] c = parseDottedVersion(candidateKey.substring(2));
            return d != null && c != null && compareDotted(d, c) >= 0;
        }
        try {
            return Integer.parseInt(dismissedKey.substring(2))
                    >= Integer.parseInt(candidateKey.substring(2));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void showUpdatePrompt(final Activity activity,
            final String versionLabel, final String downloadUrl,
            final String releaseKey) {
        new AlertDialog.Builder(activity)
                .setTitle("Update available: " + versionLabel)
                .setMessage("There's an update — do you want to download?")
                .setPositiveButton("Download", (dialog, which) ->
                        downloadAndInstall(activity, downloadUrl, releaseKey))
                .setNegativeButton("Later", (dialog, which) ->
                        rememberDismissed(activity, releaseKey))
                .setOnCancelListener(dialog -> rememberDismissed(activity, releaseKey))
                .show();
    }

    /**
     * Fix 14 (vc29): download the release APK inside the app and
     * hand it to the system installer — see the class doc. The
     * download runs on a background thread behind a progress
     * dialog; the install intent is fired from the UI thread once
     * the file is complete.
     */
    private static void downloadAndInstall(final Activity activity,
            final String downloadUrl, final String releaseKey) {
        final Context appContext = activity.getApplicationContext();
        final File outFile = new File(
                new File(appContext.getCacheDir(), "updates"), "xd-update.apk");
        final ProgressDialog progress = new ProgressDialog(activity);
        progress.setMessage("Downloading update…");
        progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
        progress.setIndeterminate(true);
        progress.setCancelable(true);
        final java.util.concurrent.atomic.AtomicBoolean cancelled =
                new java.util.concurrent.atomic.AtomicBoolean();
        progress.setOnCancelListener(dialog -> cancelled.set(true));
        progress.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = downloadApk(downloadUrl, outFile, cancelled, percent ->
                            activity.runOnUiThread(() -> {
                                if (percent < 0) {
                                    progress.setIndeterminate(true);
                                } else {
                                    progress.setIndeterminate(false);
                                    progress.setMax(100);
                                    progress.setProgress(percent);
                                }
                            }));
                } catch (Throwable t) {
                    Log.i(TAG, "in-app download failed: " + t.getMessage());
                    ok = false;
                }
                final boolean success = ok;
                activity.runOnUiThread(() -> {
                    try {
                        progress.dismiss();
                    } catch (Throwable ignored) {
                        // Dialog already gone with its activity.
                    }
                    if (cancelled.get())
                        return; // User backed out: stay quiet.
                    if (activity.isFinishing() || activity.isDestroyed())
                        return;
                    if (success) {
                        if (launchInstaller(activity, outFile)) {
                            // Fix 15 (belt-and-braces): the
                            // release was downloaded and handed to
                            // the installer — remember it in the
                            // same dismissal memory "Later" uses,
                            // so this version can never prompt
                            // again on this build (see the class
                            // doc's Fix 15 paragraph).
                            rememberDismissed(activity, releaseKey);
                        } else {
                            openInBrowser(activity, downloadUrl);
                        }
                    } else {
                        openInBrowser(activity, downloadUrl);
                    }
                });
            }
        }, "XD-UpdateDownload").start();
    }

    private interface DownloadProgress {
        /** Percent 0–100, or -1 when the size is unknown. */
        void onProgress(int percent);
    }

    /**
     * Streams the APK at {@code url} to {@code outFile}. Returns
     * true only when the transfer completed and the file is
     * non-empty. A cancel deletes the partial file.
     */
    private static boolean downloadApk(String url, File outFile,
            java.util.concurrent.atomic.AtomicBoolean cancelled,
            DownloadProgress progressListener) throws Exception {
        File dir = outFile.getParentFile();
        if (dir != null && !dir.exists() && !dir.mkdirs())
            return false;
        HttpURLConnection connection =
                (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(30_000);
            connection.setRequestProperty("User-Agent", "XD-UpdateCheck");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK)
                return false;
            int total = connection.getContentLength();
            InputStream in = connection.getInputStream();
            FileOutputStream out = new FileOutputStream(outFile);
            try {
                byte[] buffer = new byte[64 * 1024];
                long copied = 0;
                int lastPercent = -2;
                int read;
                while ((read = in.read(buffer)) != -1) {
                    if (cancelled.get()) {
                        out.close();
                        //noinspection ResultOfMethodCallIgnored
                        outFile.delete();
                        return false;
                    }
                    out.write(buffer, 0, read);
                    copied += read;
                    int percent = total > 0
                            ? (int) (copied * 100 / total) : -1;
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        progressListener.onProgress(percent);
                    }
                }
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
            return outFile.length() > 0;
        } finally {
            connection.disconnect();
        }
    }

    /**
     * Hands the downloaded APK to the system package installer via
     * the app's FileProvider. If the user has not granted "install
     * unknown apps" for XD, the installer itself routes them to
     * that system prompt. Returns false when no installer could be
     * launched, so the caller can fall back to the browser.
     */
    private static boolean launchInstaller(Activity activity, File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(activity,
                    activity.getPackageName() + ".provider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri,
                    "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(intent);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "could not launch installer: " + t.getMessage());
            return false;
        }
    }

    /** vc28's Download behavior, kept as the failure fallback. */
    private static void openInBrowser(Activity activity, String downloadUrl) {
        try {
            activity.startActivity(
                    new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)));
        } catch (Throwable t) {
            // No browser / handler: stay silent rather than crash
            // over an optional prompt.
            Log.i(TAG, "could not open download: " + t.getMessage());
        }
    }

    private static void rememberDismissed(Context context, String releaseKey) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DISMISSED_VERSION, releaseKey)
                .apply();
    }
}
