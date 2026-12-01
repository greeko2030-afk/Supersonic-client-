package net.kdt.pojavlaunch;

import android.app.ActivityManager;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Automatic updater that uses GitHub Releases WITHOUT the GitHub API
 * (the API has a small rate limit, normal github.com pages do not).
 *
 * How it works:
 *  1. checkInBackground() is called when the intro screen opens. It runs on a background thread.
 *  2. It opens https://github.com/OWNER/REPO/releases/latest . GitHub redirects that address to
 *     the newest release (".../releases/tag/v1.0.3"), so the newest tag is read from the redirect.
 *  3. If that tag is higher than the installed version, the APK is downloaded from
 *     https://github.com/OWNER/REPO/releases/download/TAG/APK_NAME with the system DownloadManager
 *     (the download keeps going even after the intro is finished).
 *  4. When the download is finished, the APK is checked (same package name, not a downgrade)
 *     and installed with PackageInstaller.
 *
 * Small updates (USE_DELTA_UPDATE): before the full download, DeltaApkUpdater builds the new APK from
 * the APK that is installed now and downloads only the parts that changed (usually a few MB instead
 * of the whole 170+ MB). When that is not possible, the full download is used as before.
 *
 * No receiver is declared in AndroidManifest.xml on purpose. PojavApplication wraps its base
 * context (LocaleUtils), and Android crashes when it starts a manifest receiver in that case
 * ("LocaleUtils cannot be cast to ContextImpl"). So the download is watched with a small
 * background thread, and the install result receiver is registered in code.
 *
 * Which version is "installed"?
 *  - After this class installs an update, the tag of that update is stored.
 *  - On the very first run there is nothing stored. Then APP_VERSION is used when it is set,
 *    otherwise the newest release at that moment is assumed to be installed.
 *
 * Android rules you cannot get around:
 *  - The user must allow "Install unknown apps" for this app once.
 *  - Android may show an "Update" confirmation button. On Android 12+ later updates can be
 *    silent when this app installed the previous version, but Android does not guarantee that.
 *  - The new APK must be signed with the same key and have the same package name.
 */
public final class AppUpdater {
    private static final String TAG = "AppUpdater";

    // ------------------------------------------------------------------ settings
    private static final String GITHUB_OWNER = "greeko2030-afk";
    private static final String GITHUB_REPO = "PojavLauncher";

    /**
     * Names of the APK file inside the release. GitHub links are case sensitive, so every
     * spelling that you use must be listed here. The first one that exists is used.
     */
    private static final String[] APK_NAMES = {
            "Supersonic-Client-beta.apk",
            "Supersonic-Client-Beta.apk"
    };

    /**
     * Version of THIS build, for example "v1.0.3". Optional.
     * Leave it empty ("") to assume that the newest release is installed on the first run.
     */
    private static final String APP_VERSION = "";

    /**
     * true: download only the changed parts of the new APK (small update). The full download is
     * used automatically when this is not possible. Set to false to always download everything.
     */
    private static final boolean USE_DELTA_UPDATE = true;

    /** true: download only on Wi-Fi (the APK is big, so this can save mobile data). */
    private static final boolean WIFI_ONLY = false;

    /** true: shows short messages about what the updater is doing. Set to false when all works. */
    private static final boolean SHOW_STATUS_TOASTS = true;

    private static final int HTTP_TIMEOUT_MS = 10000;
    private static final long CHECK_THROTTLE_MS = 60 * 1000L; // check GitHub at most once a minute

    // ------------------------------------------------------------------ internals
    private static final String PREFS = "app_updater_tags";
    private static final String K_LAST_CHECK = "last_check";
    private static final String K_INSTALLED_TAG = "installed_tag";   // version that is installed
    private static final String K_FAILED_TAG = "failed_tag";         // release that cannot be installed
    private static final String K_DL_ID = "download_id";
    private static final String K_DL_TAG = "download_tag";
    private static final String K_DL_DONE = "download_done";
    private static final String K_DL_DELTA = "download_is_small_update"; // the file was built as a small update
    private static final String K_DELTA_FAILED_TAG = "small_update_failed_tag";
    private static final String K_PENDING_TAG = "pending_tag";
    private static final String K_PENDING_START = "pending_started_at";

    private static final String ACTION_INSTALL_RESULT = "net.kdt.pojavlaunch.UPDATE_INSTALL_RESULT";
    private static final String CHANNEL_ID = "app_update";
    private static final int NOTIFICATION_ID = 7421;

    private static final AtomicBoolean sRunning = new AtomicBoolean(false);
    private static final AtomicBoolean sWatching = new AtomicBoolean(false);
    private static boolean sInstallReceiverRegistered = false;
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    /** Short text that explains why the last GitHub request failed. */
    private static volatile String sLastError = "unknown error";

    private AppUpdater() { }

    // ================================================================== public API

    /** Starts the update check on a background thread. Safe to call many times. */
    public static void checkInBackground(Context context) {
        final Context app = context.getApplicationContext();
        if (!sRunning.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                runCheck(app);
            } catch (Throwable t) {
                Log.e(TAG, "Update check failed", t);
            } finally {
                sRunning.set(false);
            }
        }, "AppUpdater");
        thread.setDaemon(true);
        thread.start();
    }

    /** Checks a finished download. Success: the APK is installed. Failure: it is cleared and retried later. */
    private static void handleDownloadFinished(Context context, SharedPreferences p, long downloadId, int status) {
        if (status == DownloadManager.STATUS_SUCCESSFUL) {
            p.edit().putBoolean(K_DL_DONE, true).apply();
            String tag = p.getString(K_DL_TAG, "");
            status(context, "Update downloaded, installing...");
            installDownloadedApk(context, p, tag);
        } else {
            int reason = getDownloadInt(context, downloadId, DownloadManager.COLUMN_REASON);
            status(context, "Update download failed (reason " + reason
                    + "). Is the APK uploaded to the release?");
            clearDownload(context, p);
        }
    }

    /**
     * Waits (on a background thread) until the running download is finished, then installs it.
     * If the app is closed before that, runCheck() finishes the job the next time the app opens.
     */
    private static void watchDownload(final Context ctx) {
        if (!sWatching.compareAndSet(false, true)) return;
        Thread thread = new Thread(() -> {
            try {
                SharedPreferences p = prefs(ctx);
                long deadline = SystemClock.uptimeMillis() + 60 * 60 * 1000L; // watch for up to 1 hour
                while (SystemClock.uptimeMillis() < deadline) {
                    long id = p.getLong(K_DL_ID, -1);
                    if (id < 0 || p.getBoolean(K_DL_DONE, false)) return;

                    int status = getDownloadInt(ctx, id, DownloadManager.COLUMN_STATUS);
                    if (status != DownloadManager.STATUS_PENDING
                            && status != DownloadManager.STATUS_RUNNING
                            && status != DownloadManager.STATUS_PAUSED) {
                        handleDownloadFinished(ctx, p, id, status);
                        return;
                    }
                    Thread.sleep(2000);
                }
            } catch (InterruptedException ignored) {
            } catch (Throwable t) {
                Log.e(TAG, "Download watcher failed", t);
            } finally {
                sWatching.set(false);
            }
        }, "AppUpdater-download");
        thread.setDaemon(true);
        thread.start();
    }

    /** Registers the install result receiver in code (not in the manifest, see the class comment). */
    private static synchronized void registerInstallReceiver(Context ctx) {
        if (sInstallReceiverRegistered) return;
        IntentFilter filter = new IntentFilter(ACTION_INSTALL_RESULT);
        BroadcastReceiver receiver = new UpdateInstallReceiver();
        if (Build.VERSION.SDK_INT >= 33) {
            ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(receiver, filter);
        }
        sInstallReceiverRegistered = true;
    }

    /** Called by UpdateInstallReceiver with the result from PackageInstaller. */
    static void onInstallStatus(Context context, Intent intent) {
        SharedPreferences p = prefs(context);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Log.i(TAG, "Install status=" + status + " message=" + message);

        switch (status) {
            case PackageInstaller.STATUS_PENDING_USER_ACTION: {
                Intent confirm = getConfirmIntent(intent);
                if (confirm != null) {
                    launchOrNotify(context, confirm, "Update ready",
                            "Tap to install the new version of Supersonic Client");
                }
                return; // keep the pending marker, the result comes later
            }
            case PackageInstaller.STATUS_SUCCESS:
                return; // the app is replaced, the new process resolves the marker
            case PackageInstaller.STATUS_FAILURE_ABORTED:
            case PackageInstaller.STATUS_FAILURE_STORAGE:
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                // The user cancelled or the phone is full. Try again on the next app start.
                p.edit().remove(K_PENDING_TAG).remove(K_PENDING_START).apply();
                showToast(context, "Update was not installed. It will be tried again next time.");
                return;
            default:
                // Signature mismatch, invalid APK, conflict... retrying never works for this release.
                String tag = p.getString(K_PENDING_TAG, p.getString(K_DL_TAG, ""));
                boolean smallUpdate = p.getBoolean(K_DL_DELTA, false);
                p.edit().remove(K_PENDING_TAG).remove(K_PENDING_START).apply();
                if (smallUpdate) {
                    // Only the small update failed. The next check uses the full download.
                    p.edit().putString(K_DELTA_FAILED_TAG, tag).apply();
                    clearDownload(context, p);
                    showToast(context, "The small update could not be installed (" + message
                            + "). The full update is used next time.");
                } else {
                    markFailed(context, p, tag);
                    showToast(context, "Update failed: " + message);
                }
        }
    }

    // ================================================================== main flow

    private static void runCheck(Context ctx) {
        SharedPreferences p = prefs(ctx);

        resolvePendingInstall(ctx, p);
        String installed = p.getString(K_INSTALLED_TAG, "");
        String failed = p.getString(K_FAILED_TAG, "");

        // 0) A download was started earlier: wait for it, or finish it if it ended while the app was closed.
        long dlId = p.getLong(K_DL_ID, -1);
        if (dlId >= 0 && !p.getBoolean(K_DL_DONE, false)) {
            int dlStatus = getDownloadInt(ctx, dlId, DownloadManager.COLUMN_STATUS);
            if (dlStatus == DownloadManager.STATUS_PENDING
                    || dlStatus == DownloadManager.STATUS_RUNNING
                    || dlStatus == DownloadManager.STATUS_PAUSED) {
                watchDownload(ctx);
            } else {
                handleDownloadFinished(ctx, p, dlId, dlStatus);
            }
            return;
        }

        // 1) A newer APK is already downloaded: install it now (works without internet).
        String dlTag = p.getString(K_DL_TAG, "");
        File apk = getApkFile(ctx);
        if (p.getBoolean(K_DL_DONE, false) && !dlTag.isEmpty() && !dlTag.equals(failed)
                && isNewer(dlTag, installed) && apk != null && apk.exists()) {
            installDownloadedApk(ctx, p, dlTag);
            return;
        }

        // 2) Ask GitHub, but not too often.
        long now = System.currentTimeMillis();
        if (now - p.getLong(K_LAST_CHECK, 0) < CHECK_THROTTLE_MS) return;
        if (!isOnline(ctx)) return;
        p.edit().putLong(K_LAST_CHECK, now).apply();

        String latest = fetchLatestTag();
        if (latest == null) {
            status(ctx, "Update check failed: " + sLastError);
            return;
        }
        Log.i(TAG, "Latest release: " + latest + ", installed: " + installed);

        // First run: decide which version is installed.
        if (installed.isEmpty()) {
            installed = APP_VERSION.isEmpty() ? latest : APP_VERSION;
            p.edit().putString(K_INSTALLED_TAG, installed).apply();
        }

        if (!isNewer(latest, installed)) {
            status(ctx, "No update. Latest release: " + latest + ", installed: " + installed);
            return;
        }
        if (latest.equals(failed)) return; // this release cannot be installed

        // 3) Do nothing if this release is already downloading or downloaded.
        if (dlTag.equals(latest)
                && (p.getBoolean(K_DL_DONE, false) || isDownloadActive(ctx, p.getLong(K_DL_ID, -1)))) {
            return;
        }

        String apkUrl = findApkUrl(latest);
        if (apkUrl == null) {
            status(ctx, "Update " + latest + " found, but the APK is missing. Upload it as "
                    + APK_NAMES[0]);
            return;
        }
        if (USE_DELTA_UPDATE && !latest.equals(p.getString(K_DELTA_FAILED_TAG, ""))
                && tryDeltaUpdate(ctx, p, latest, apkUrl)) {
            return; // the small update is ready and its installation was started
        }
        status(ctx, "Update found: " + latest + ". Downloading in background...");
        startDownload(ctx, p, latest, apkUrl);
        watchDownload(ctx);
    }

    /** If an update was started earlier, check whether it really got installed. */
    private static void resolvePendingInstall(Context ctx, SharedPreferences p) {
        String pendingTag = p.getString(K_PENDING_TAG, "");
        if (pendingTag.isEmpty()) return;
        long started = p.getLong(K_PENDING_START, 0);
        long lastUpdate = 0;
        try {
            lastUpdate = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).lastUpdateTime;
        } catch (Exception ignored) { }

        SharedPreferences.Editor e = p.edit();
        if (lastUpdate >= started) {
            Log.i(TAG, "Update " + pendingTag + " installed successfully");
            e.putString(K_INSTALLED_TAG, pendingTag);
            deleteApk(ctx);
            e.remove(K_DL_ID).remove(K_DL_TAG).remove(K_DL_DONE).remove(K_DL_DELTA);
        }
        e.remove(K_PENDING_TAG).remove(K_PENDING_START).apply();
    }

    // ================================================================== version compare

    /** true when version a is higher than version b ("v1.0.4" is higher than "v1.0.3"). */
    private static boolean isNewer(String a, String b) {
        if (a == null || a.isEmpty() || b == null || b.isEmpty()) return false;
        int[] x = parseVersion(a);
        int[] y = parseVersion(b);
        int length = Math.max(x.length, y.length);
        for (int i = 0; i < length; i++) {
            int xi = i < x.length ? x[i] : 0;
            int yi = i < y.length ? y[i] : 0;
            if (xi != yi) return xi > yi;
        }
        return false;
    }

    /** "v1.0.3-beta" -> [1, 0, 3]. Only the numbers are used. */
    private static int[] parseVersion(String version) {
        String[] parts = version.replaceAll("[^0-9]+", " ").trim().split(" ");
        int[] numbers = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                numbers[i] = parts[i].isEmpty() ? 0 : Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                numbers[i] = 0;
            }
        }
        return numbers;
    }

    // ================================================================== GitHub (no API)

    /** Reads the newest release tag from the redirect of /releases/latest. Tries twice. */
    private static String fetchLatestTag() {
        for (int attempt = 1; attempt <= 2; attempt++) {
            sLastError = "unknown error";
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO + "/releases/latest");
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false); // the redirect address is what we need
                conn.setUseCaches(false);
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "Supersonic-Client-Updater");

                int code = conn.getResponseCode();
                String location = conn.getHeaderField("Location");
                if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && location != null) {
                    String marker = "/releases/tag/";
                    int index = location.indexOf(marker);
                    if (index >= 0) {
                        String tag = location.substring(index + marker.length());
                        int cut = tag.indexOf('?');
                        if (cut >= 0) tag = tag.substring(0, cut);
                        tag = URLDecoder.decode(tag, "UTF-8");
                        if (!tag.isEmpty()) return tag;
                    }
                    sLastError = "this repository has no release yet";
                } else if (code == 404) {
                    sLastError = "HTTP 404, repository not found or it is private (it must be public)";
                } else {
                    sLastError = "HTTP " + code;
                }
                return null; // an answer was received, retrying will not change it
            } catch (IOException e) {
                sLastError = describeError(e);
                Log.w(TAG, "Could not reach GitHub", e);
            } catch (Throwable t) {
                sLastError = describeError(t);
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
            try {
                Thread.sleep(1500); // network problem: wait a little and try again
            } catch (InterruptedException e) {
                return null;
            }
        }
        return null;
    }

    /** Returns the download link of the APK of a release, or null when the APK is not there. */
    private static String findApkUrl(String tag) {
        for (String name : APK_NAMES) {
            String url = "https://github.com/" + GITHUB_OWNER + "/" + GITHUB_REPO
                    + "/releases/download/" + Uri.encode(tag) + "/" + Uri.encode(name);
            if (urlExists(url)) return url;
        }
        return null;
    }

    /** Asks only for the first byte, so nothing big is downloaded. */
    private static boolean urlExists(String address) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(address).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setUseCaches(false);
            conn.setConnectTimeout(HTTP_TIMEOUT_MS);
            conn.setReadTimeout(HTTP_TIMEOUT_MS);
            conn.setRequestProperty("Range", "bytes=0-0");
            conn.setRequestProperty("User-Agent", "Supersonic-Client-Updater");
            int code = conn.getResponseCode();
            return code == 200 || code == 206;
        } catch (Throwable t) {
            Log.w(TAG, "Could not check " + address, t);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String describeError(Throwable t) {
        String message = t.getMessage();
        return t.getClass().getSimpleName() + (message == null ? "" : ": " + message);
    }

    // ================================================================== small update

    /**
     * Builds the new APK from the installed one and downloads only what changed.
     *
     * @return true when the new APK is ready and its installation was started; false when the
     *         caller must use the full download
     */
    private static boolean tryDeltaUpdate(Context ctx, SharedPreferences p, String tag, String apkUrl) {
        try {
            File apk = getApkFile(ctx);
            ApplicationInfo appInfo = ctx.getApplicationInfo();
            if (apk == null || appInfo.sourceDir == null) return false;
            if (appInfo.splitSourceDirs != null && appInfo.splitSourceDirs.length > 0) return false; // split APKs
            if (WIFI_ONLY && isMetered(ctx)) return false; // the full download waits for Wi-Fi by itself

            clearDownload(ctx, p); // remove an older download first
            status(ctx, "Update " + tag + " found. Preparing a small update...");
            DeltaApkUpdater.Result result = DeltaApkUpdater.build(new File(appInfo.sourceDir), apkUrl, apk);
            if (!result.ok) {
                Log.w(TAG, "Small update is not possible: " + result.message);
                status(ctx, "Small update is not possible (" + result.message + "). Using the full download.");
                deleteApk(ctx);
                return false;
            }
            if (!isSignedApk(ctx, apk)) {
                status(ctx, "The small update did not pass the signature check. Using the full download.");
                deleteApk(ctx);
                return false;
            }
            status(ctx, "Small update ready: " + formatMegabytes(result.downloadedBytes)
                    + " downloaded instead of " + formatMegabytes(result.totalBytes) + ".");
            p.edit()
                    .putString(K_DL_TAG, tag)
                    .putBoolean(K_DL_DONE, true)
                    .putBoolean(K_DL_DELTA, true)
                    .remove(K_DL_ID)
                    .apply();
            installDownloadedApk(ctx, p, tag);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Small update failed", t);
            deleteApk(ctx);
            return false;
        }
    }

    /** Android checks the signature of the file (it reads the whole APK), so a wrong file is found before installing. */
    @SuppressWarnings("deprecation")
    private static boolean isSignedApk(Context ctx, File apk) {
        try {
            PackageManager pm = ctx.getPackageManager();
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo info = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                return info != null && info.signingInfo != null && info.signingInfo.getApkContentsSigners().length > 0;
            }
            PackageInfo info = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
            return info != null && info.signatures != null && info.signatures.length > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean isMetered(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String formatMegabytes(long bytes) {
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    // ================================================================== download

    private static void startDownload(Context ctx, SharedPreferences p, String tag, String apkUrl) {
        File apk = getApkFile(ctx);
        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        if (apk == null || dm == null) return;

        clearDownload(ctx, p); // remove an older download first

        DownloadManager.Request request = new DownloadManager.Request(Uri.parse(apkUrl));
        request.setTitle("Supersonic Client update");
        request.setDescription(tag);
        request.setMimeType("application/vnd.android.package-archive");
        request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE);
        request.setAllowedOverRoaming(false);
        if (WIFI_ONLY) request.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI);
        request.setDestinationUri(Uri.fromFile(apk));

        long id = dm.enqueue(request);
        p.edit()
                .putLong(K_DL_ID, id)
                .putString(K_DL_TAG, tag)
                .putBoolean(K_DL_DONE, false)
                .apply();
        Log.i(TAG, "Started download of " + tag + " (id " + id + ")");
    }

    private static int getDownloadInt(Context ctx, long id, String column) {
        DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return -1;
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (c != null && c.moveToFirst()) {
                return c.getInt(c.getColumnIndexOrThrow(column));
            }
        } catch (Throwable ignored) { }
        return DownloadManager.STATUS_FAILED;
    }

    private static boolean isDownloadActive(Context ctx, long id) {
        if (id < 0) return false;
        int status = getDownloadInt(ctx, id, DownloadManager.COLUMN_STATUS);
        return status == DownloadManager.STATUS_PENDING
                || status == DownloadManager.STATUS_RUNNING
                || status == DownloadManager.STATUS_PAUSED;
    }

    private static void clearDownload(Context ctx, SharedPreferences p) {
        long oldId = p.getLong(K_DL_ID, -1);
        if (oldId >= 0) {
            try {
                DownloadManager dm = (DownloadManager) ctx.getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm != null) dm.remove(oldId);
            } catch (Throwable ignored) { }
        }
        deleteApk(ctx);
        p.edit().remove(K_DL_ID).remove(K_DL_TAG).remove(K_DL_DONE).remove(K_DL_DELTA).apply();
    }

    private static File getApkFile(Context ctx) {
        File dir = ctx.getExternalFilesDir("updates");
        if (dir == null) return null;
        if (!dir.exists() && !dir.mkdirs()) return null;
        return new File(dir, "update.apk");
    }

    private static void deleteApk(Context ctx) {
        File apk = getApkFile(ctx);
        if (apk != null && apk.exists()) //noinspection ResultOfMethodCallIgnored
            apk.delete();
    }

    private static void markFailed(Context ctx, SharedPreferences p, String tag) {
        p.edit().putString(K_FAILED_TAG, tag).apply();
        clearDownload(ctx, p);
    }

    // ================================================================== install

    private static synchronized void installDownloadedApk(Context ctx, SharedPreferences p, String tag) {
        File apk = getApkFile(ctx);
        if (apk == null || !apk.exists()) {
            clearDownload(ctx, p);
            return;
        }
        PackageManager pm = ctx.getPackageManager();

        // 1) Check the APK before installing it.
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
        if (archive == null) {
            Log.w(TAG, "Downloaded file is not a valid APK");
            status(ctx, "Update skipped: downloaded file is not a valid APK");
            if (p.getBoolean(K_DL_DELTA, false)) {
                p.edit().putString(K_DELTA_FAILED_TAG, tag).apply(); // use the full download next time
            }
            clearDownload(ctx, p);
            return;
        }
        if (!ctx.getPackageName().equals(archive.packageName)) {
            Log.w(TAG, "APK package " + archive.packageName + " does not match " + ctx.getPackageName());
            status(ctx, "Update skipped: APK package is " + archive.packageName
                    + " but this app is " + ctx.getPackageName());
            markFailed(ctx, p, tag);
            return;
        }
        try {
            PackageInfo current = pm.getPackageInfo(ctx.getPackageName(), 0);
            if (getVersionCode(archive) < getVersionCode(current)) {
                Log.w(TAG, "Release APK is older than the installed app (downgrade), skipping");
                status(ctx, "Update skipped: release APK version code " + getVersionCode(archive)
                        + " is lower than installed " + getVersionCode(current));
                markFailed(ctx, p, tag);
                return;
            }
        } catch (PackageManager.NameNotFoundException e) {
            return;
        }

        // 2) The user must allow "Install unknown apps" for this app.
        if (Build.VERSION.SDK_INT >= 26 && !pm.canRequestPackageInstalls()) {
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + ctx.getPackageName()));
            showToast(ctx, "Allow \"Install unknown apps\" to update Supersonic Client");
            launchOrNotify(ctx, settings, "Allow app updates",
                    "Tap to allow Supersonic Client to install its own updates");
            return;
        }

        // 3) Install with PackageInstaller.
        PackageInstaller installer = pm.getPackageInstaller();
        abandonOldSessions(installer);

        int sessionId = -1;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(ctx.getPackageName());
            params.setSize(apk.length());
            if (Build.VERSION.SDK_INT >= 31) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
            }
            sessionId = installer.createSession(params);

            try (PackageInstaller.Session session = installer.openSession(sessionId)) {
                try (InputStream in = new FileInputStream(apk);
                     OutputStream out = session.openWrite("update.apk", 0, apk.length())) {
                    byte[] buffer = new byte[65536];
                    int n;
                    while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                    session.fsync(out);
                }

                registerInstallReceiver(ctx);
                Intent resultIntent = new Intent(ACTION_INSTALL_RESULT).setPackage(ctx.getPackageName());
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                PendingIntent pending = PendingIntent.getBroadcast(ctx, sessionId, resultIntent, flags);

                p.edit()
                        .putString(K_PENDING_TAG, tag)
                        .putLong(K_PENDING_START, System.currentTimeMillis())
                        .apply();
                session.commit(pending.getIntentSender());
                Log.i(TAG, "Install session committed");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Could not install the update", t);
            status(ctx, "Update install error: " + t);
            p.edit().remove(K_PENDING_TAG).remove(K_PENDING_START).apply();
            if (sessionId != -1) {
                try { installer.abandonSession(sessionId); } catch (Throwable ignored) { }
            }
        }
    }

    private static void abandonOldSessions(PackageInstaller installer) {
        if (Build.VERSION.SDK_INT < 24) return;
        try {
            for (PackageInstaller.SessionInfo info : installer.getMySessions()) {
                installer.abandonSession(info.getSessionId());
            }
        } catch (Throwable ignored) { }
    }

    private static long getVersionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    @SuppressWarnings("deprecation")
    private static Intent getConfirmIntent(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
        }
        return intent.getParcelableExtra(Intent.EXTRA_INTENT);
    }

    // ================================================================== helpers

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @SuppressWarnings("deprecation")
    private static boolean isOnline(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo info = cm == null ? null : cm.getActiveNetworkInfo();
            return info != null && info.isConnected();
        } catch (Throwable t) {
            return true; // let the real request decide
        }
    }

    /** True when one of this app's screens is in front of the user. */
    private static boolean isAppInForeground() {
        ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(info);
        return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
    }

    /**
     * Opens the screen right away when the app is in front.
     * Android blocks screens that start from the background, so then a notification is shown.
     */
    private static void launchOrNotify(Context ctx, Intent intent, String title, String text) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (isAppInForeground()) {
            try {
                ctx.startActivity(intent);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "Could not open the screen directly", t);
            }
        }
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            Notification.Builder builder;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_DEFAULT));
                builder = new Notification.Builder(ctx, CHANNEL_ID);
            } else {
                builder = new Notification.Builder(ctx);
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent content = PendingIntent.getActivity(ctx, NOTIFICATION_ID, intent, flags);
            builder.setSmallIcon(ctx.getApplicationInfo().icon)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(content)
                    .setAutoCancel(true);
            nm.notify(NOTIFICATION_ID, builder.build());
        } catch (Throwable t) {
            Log.w(TAG, "Could not show the update notification", t);
        }
    }

    /** Short status message (only when SHOW_STATUS_TOASTS is true). */
    private static void status(Context ctx, String text) {
        Log.i(TAG, text);
        if (SHOW_STATUS_TOASTS) showToast(ctx, text);
    }

    private static void showToast(final Context ctx, final String text) {
        sMainHandler.post(() -> Toast.makeText(ctx, text, Toast.LENGTH_LONG).show());
    }
}
