package com.flycast.emulator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * XD VMU-3 Fix 12 (vc27): in-app update check. Fix 13 (vc28):
 * dotted public release tags recognized alongside build numbers.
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
 * Everything about the check is fail-silent by design: offline, the
 * repo or release not existing yet (true today — TheXeffect/xd has
 * not been created), an unparsable tag, a missing APK asset, or any
 * other error leaves the app behaving exactly as it did before this
 * checker existed. No spinners, no error UI.
 */
public final class UpdateChecker {
    private static final String TAG = "XD-UpdateCheck";
    private static final String LATEST_RELEASE_URL =
            "https://api.github.com/repos/TheXeffect/xd/releases/latest";
    private static final String PREFS_NAME = "update_checker";
    private static final String KEY_DISMISSED_VERSION = "dismissed_version";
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
                // decides. Only this side dotted: the installed
                // build predates public versioning, so any dotted
                // public release is newer (see the class doc).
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
                .setPositiveButton("Download", (dialog, which) -> {
                    try {
                        activity.startActivity(
                                new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl)));
                    } catch (Throwable t) {
                        // No browser / handler: stay silent rather
                        // than crash over an optional prompt.
                        Log.i(TAG, "could not open download: " + t.getMessage());
                    }
                })
                .setNegativeButton("Later", (dialog, which) ->
                        rememberDismissed(activity, releaseKey))
                .setOnCancelListener(dialog -> rememberDismissed(activity, releaseKey))
                .show();
    }

    private static void rememberDismissed(Context context, String releaseKey) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_DISMISSED_VERSION, releaseKey)
                .apply();
    }
}
