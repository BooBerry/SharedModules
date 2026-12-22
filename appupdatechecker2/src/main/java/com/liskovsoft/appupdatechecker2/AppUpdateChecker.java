package com.liskovsoft.appupdatechecker2;

import android.content.Context;
import android.os.Build;
import android.content.pm.PackageInfo;
import android.net.Uri;

import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.liskovsoft.appupdatechecker2.core.AppDownloader;
import com.liskovsoft.appupdatechecker2.core.AppDownloaderListener;
import com.liskovsoft.appupdatechecker2.core.AppVersionChecker;
import com.liskovsoft.appupdatechecker2.core.AppVersionCheckerListener;
import com.liskovsoft.appupdatechecker2.other.SettingsManager;
import com.liskovsoft.sharedutils.helpers.FileHelpers;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.mylogger.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public class AppUpdateChecker implements AppVersionCheckerListener, AppDownloaderListener {
    private static final String TAG = AppUpdateChecker.class.getSimpleName();
    private static final int FRESH_TIME_MS = 15 * 60 * 1_000; // 15 minutes
    private static final int MIN_APK_SIZE_BYTES = 1_000_000; // 1 MB
    private final Context mContext;
    private final AppVersionChecker mVersionChecker;
    private final AppDownloader mDownloader;
    private final AppUpdateCheckerListener mListener;
    private final SettingsManager mSettingsManager;
    private List<String> mChangeLog;
    private Map<String, List<String>> mChangelogByVersion;
    private String mLatestVersionName;
    private int mLatestVersionNumber;

    public AppUpdateChecker(Context context, AppUpdateCheckerListener listener) {
        this(context, listener, MIN_APK_SIZE_BYTES);
    }

    public AppUpdateChecker(Context context, AppUpdateCheckerListener listener, int minApkSizeBytes) {
        Log.d(TAG, "Starting...");

        // Only where it may have to ask for the storage permission (Android 6 and before, see FileHelpers#checkCachePermissions).
        // Elsewhere it asks for nothing, and its look at the external cache dir is a call to the system's storage service on the
        // caller's thread: the main one, as the app starts. electriceel G1VTVZX2 #1-#3: three "isn't responding" exits in 65 s on a
        // TCL TV (Android 14), each with the main thread in StorageManager.mkdirs under this constructor. The download makes its
        // own dir on its own thread (see AppDownloader).
        if (Build.VERSION.SDK_INT <= 23) {
            FileHelpers.checkCachePermissions(context); // should be an Activity context
        }

        mContext = context.getApplicationContext();
        mListener = listener;
        mVersionChecker = new AppVersionChecker(mContext, this);
        mDownloader = new AppDownloader(mContext, this, minApkSizeBytes);
        mSettingsManager = new SettingsManager(mContext);

        // Cleanup the storage. I don't want to accidentally install old version.
        //FileHelpers.delete(mSettingsManager.getApkPath());
    }

    /**
     * You normally shouldn't need to call this, as {@link #checkForUpdates(String[] versionListUrls)} checks it before doing any updates.
     *
     * @return true if the updater should check for updates
     */
    private boolean isStale() {
        if (mSettingsManager.getMinIntervalMs() < 0) {
            return false;
        }

        return System.currentTimeMillis() - mSettingsManager.getLastCheckedMs() > mSettingsManager.getMinIntervalMs();
    }

    public void checkForUpdates(String updateManifestUrl) {
        checkForUpdates(new String[]{updateManifestUrl});
    }

    /**
     * Checks for updates if updates haven't been checked for recently and if checking is enabled.
     */
    public void checkForUpdates(String[] updateManifestUrls) {
        if (isUpdateCheckEnabled() && isStale()) {
            checkForUpdatesInt(updateManifestUrls);
        } else {
            mListener.onUpdateError(new IllegalStateException(AppUpdateCheckerListener.UPDATE_CHECK_DISABLED));
        }
    }

    public void forceCheckForUpdates(String updateManifestUrl) {
        forceCheckForUpdates(new String[]{updateManifestUrl});
    }

    public void forceCheckForUpdates(String[] updateManifestUrls) {
        checkForUpdatesInt(updateManifestUrls);
    }

    private void checkForUpdatesInt(String[] updateManifestUrls) {
        if (!checkPostponed()) {
            Uri[] uris = new Uri[updateManifestUrls.length];

            for (int i = 0; i < updateManifestUrls.length; i++) {
                uris[i] = Uri.parse(updateManifestUrls[i]);
            }

            checkForUpdatesInt(uris);
        }
    }

    private void checkForUpdatesInt(Uri[] updateManifestUrls) {
        if (!checkPostponed()) {
            mVersionChecker.checkForUpdates(updateManifestUrls);
        }
    }

    private boolean checkPostponed() {
        return false;
    }

    @Override
    public void onChangelogReceived(boolean isLatestVersion, String latestVersionName, int latestVersionNumber, List<String> changelog,
                                    Map<String, List<String>> changelogByVersion, Uri[] downloadUris) {
        if (!isLatestVersion) {
            if (downloadUris != null) {
                mChangeLog = changelog;
                mChangelogByVersion = changelogByVersion;
                mLatestVersionName = latestVersionName;
                mLatestVersionNumber = latestVersionNumber;

                // By the name: versions can share a versionCode (see AppVersionChecker)
                if (Helpers.equals(latestVersionName, mSettingsManager.getLatestVersionName()) &&
                        checkApk(mSettingsManager.getApkPath())) {
                    mListener.onUpdateFound(latestVersionName, changelog, changelogByVersion, mSettingsManager.getApkPath());
                } else {
                    mDownloader.download(downloadUris);
                }
            }
        } else {
            // No update is needed.
            mSettingsManager.setLastCheckedMs(System.currentTimeMillis());

            // Remove old apks.
            FileHelpers.delete(mSettingsManager.getApkPath());
            // And the part a cut download of one left for its next try
            mDownloader.dropPart();

            mListener.onUpdateError(new IllegalStateException(AppUpdateCheckerListener.LATEST_VERSION));
        }
    }

    @Override
    public void onApkDownloaded(String path) {
        // Report it, or the listener waits forever (e.g. a broken file, or another package's apk)
        String problem = getApkProblem(path);

        if (problem != null) {
            String msg = "Downloaded apk isn't an update of " + mContext.getPackageName();
            Log.e(TAG, msg + ": " + problem);
            // The try that downloaded it failed after all
            List<UpdateCheckException.Try> tries = new ArrayList<>(mDownloader.getLastTries());
            IllegalStateException error = new IllegalStateException(problem);

            if (!tries.isEmpty()) {
                int last = tries.size() - 1;
                tries.set(last, tries.get(last).withError(error, null));
            }

            mListener.onUpdateError(new UpdateCheckException(UpdateCheckException.STAGE_APK, msg, tries, mLatestVersionName, error));
            return;
        }

        mSettingsManager.setApkPath(path);
        mSettingsManager.setLatestVersionName(mLatestVersionName);
        mSettingsManager.setLatestVersionNumber(mLatestVersionNumber);

        Log.d(TAG, "App update received. Apk path: " + path);
        Log.d(TAG, "App update received. Changelog: " + mChangeLog);

        mListener.onUpdateFound(mLatestVersionName, mChangeLog, mChangelogByVersion, path);
    }

    @Override
    public void onCheckError(Exception e) {
        mListener.onUpdateError(e);
    }

    @Override
    public void onDownloadError(Exception e) {
        // With the version it was to download
        if (e instanceof UpdateCheckException && ((UpdateCheckException) e).getVersionName() == null) {
            UpdateCheckException error = (UpdateCheckException) e;
            e = new UpdateCheckException(error.getStage(), error.getMessage(), error.getTries(), mLatestVersionName, error.getCause());
        }

        mListener.onUpdateError(e);
    }

    @Override
    public void processDownloadUrls(Uri[] downloadUrls) {
        String preferredHost = getPreferredHost();

        if (preferredHost == null) {
            return;
        }

        Arrays.sort(downloadUrls, ((o1, o2) -> {
            boolean firstMatch = o1 != null && Helpers.equals(preferredHost, o1.getHost());
            boolean secondMatch = o2 != null && Helpers.equals(preferredHost, o2.getHost());

            return firstMatch == secondMatch ? 0 : firstMatch ? -1 : 1;
        }));
    }

    /**
     * Has the system's installer install the apk downloaded, or, where that would crash, installs it in a session of the app's own (see
     * SessionInstaller)
     *
     * @param onError on the main thread: why the app's own install failed. The system's installer tells the user of its failures itself.
     */
    public void installUpdate(Consumer<Exception> onError) {
        String path = mSettingsManager.getApkPath();

        if (path == null || !SessionInstaller.isNeeded(mContext)) {
            Helpers.installPackage(mContext, path);
            return;
        }

        SessionInstaller.install(mContext, new File(path), error -> {
            // The reason alone, e.g. "INSTALL_FAILED_UPDATE_INCOMPATIBLE: …": the toast tells it after "Update error", in two lines at most
            String reason = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
            onError.accept(new UpdateCheckException(UpdateCheckException.STAGE_INSTALL, reason, Collections.emptyList(),
                    mSettingsManager.getLatestVersionName(), error));
        });
    }

    /**
     * Whether there's room to install the apk downloaded (see InstallSpace): null when there's no apk, or the storage can't be read.
     * Asks the system's storage service: not on the main thread.
     */
    @Nullable
    @WorkerThread
    public InstallSpace getInstallSpace() {
        String path = mSettingsManager.getApkPath();
        File apk = path != null ? new File(path) : null;

        return apk != null && apk.isFile() ?
                InstallSpace.forInstall(mContext, apk.length(), InstallSpace.nativeLibBytes(apk, Build.SUPPORTED_ABIS)) : null;
    }

    /**
     * The apk downloaded is there and is an update of the app, however old (see #getApkProblem): false when it's gone, e.g. Clear storage,
     * or an apk an older version kept in the cache that Android cleared (see AppDownloader#APK_DIR). Reads the file: not on the main
     * thread.
     */
    @WorkerThread
    public boolean hasApk() {
        String path = mSettingsManager.getApkPath();

        return path != null && new File(path).isFile() && getArchiveProblem(path) == null;
    }

    public boolean isUpdateCheckEnabled() {
        return mSettingsManager.getMinIntervalMs() > 0;
    }

    public void setUpdateCheckEnabled(boolean enable) {
        mSettingsManager.setMinIntervalMs(enable ? SettingsManager.CHECK_INTERVAL_DEFAULT_MS : -1);
    }

    public String getPreferredHost() {
        return mSettingsManager.getPreferredHost();
    }

    public void setPreferredHost(String host) {
        mSettingsManager.setPreferredHost(host);
    }

    /**
     * Checks the package is not broken
     */
    private boolean checkApk(String path) {
        return getApkProblem(path) == null;
    }

    /**
     * Why the file isn't an update of the app, e.g. "not an apk": null when it is
     */
    @Nullable
    @SuppressWarnings("deprecation")
    private String getApkProblem(String path) {
        if (!FileHelpers.isFreshFile(path, FRESH_TIME_MS)) {
            File file = path != null ? new File(path) : null;

            if (file == null || !file.exists()) {
                return "no file";
            }

            // See FileHelpers#isFreshFile
            return file.length() / 1024 < 1_000 ? "under 1 MB: " + file.length() + " bytes" :
                    "older than " + FRESH_TIME_MS / 60_000 + " min";
        }

        return getArchiveProblem(path);
    }

    /**
     * Why the file there isn't an apk of the app, e.g. "not an apk": null when it is
     */
    @Nullable
    @SuppressWarnings("deprecation")
    private String getArchiveProblem(String path) {
        PackageInfo archInfo = mContext.getPackageManager().getPackageArchiveInfo(path, 0);

        if (archInfo == null) {
            return "not an apk: " + new File(path).length() + " bytes";
        }

        return mContext.getPackageName().equals(archInfo.packageName) ? null : "the apk of " + archInfo.packageName;
    }
}
