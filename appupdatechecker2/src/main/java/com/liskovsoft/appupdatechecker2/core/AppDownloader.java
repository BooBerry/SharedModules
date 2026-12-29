package com.liskovsoft.appupdatechecker2.core;

import android.content.Context;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.URLUtil;

import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.liskovsoft.appupdatechecker2.InstallSpace;
import com.liskovsoft.appupdatechecker2.NotEnoughSpaceException;
import com.liskovsoft.appupdatechecker2.UpdateCheckException;
import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager;
import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager.MyRequest;
import com.liskovsoft.sharedutils.helpers.FileHelpers;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Usage:
 * <pre>
 *   downloader = new AppDownloader(ctx, listener);
 *   downloader.download(new String[]{"http://serverurl/appfile.apk"});
 * </pre>
 */
public class AppDownloader {
    private static final String TAG = AppDownloader.class.getSimpleName();
    private static final String CURRENT_APK = "update.apk";
    /**
     * Of the apk downloaded from one server while the file keeps a part of another's (see AppDownloadTask#downloadPackage): moved to
     * CURRENT_APK when it's whole, deleted when it isn't
     */
    private static final String NEXT_APK = "update.next.apk";
    /**
     * Of the apk, in no_backup (see #getApkDir). It was in the cache dir, which Android empties on its own: when the storage runs low
     * (under 1.5 times its reserve, back to twice it), and with Clear cache in Settings, which the user is told to do to make room (see
     * InstallSpace). On the onn 4K Pro (Android 14) on 2026-12-14 the apk was gone by the time Install update was pressed, and the
     * installer said "There was a problem parsing the package". Not in the files dir: the app's Auto Backup takes it, up to 25 MB.
     * The installer reads it through the update provider (see provider_paths.xml).
     */
    private static final String APK_DIR = "updates";
    private final Context mContext;
    private boolean mInProgress;
    private final AppDownloaderListener mListener;
    private final int mMinApkSizeBytes;
    private AppDownloadTask mDownloadTask;
    /**
     * Of the last download, each URL tried: what a failure of the apk it got reports (see AppUpdateChecker#onApkDownloaded)
     */
    private List<UpdateCheckException.Try> mLastTries = Collections.emptyList();

    public AppDownloader(Context context, AppDownloaderListener listener, int minApkSizeBytes) {
        mContext = context;
        mListener = listener;
        mMinApkSizeBytes = minApkSizeBytes;
    }

    /**
     * Where the apk is downloaded to (see APK_DIR), made when it isn't there: null when it can't be. Not on the main thread.
     */
    @Nullable
    @WorkerThread
    static File getApkDir(Context context) {
        File noBackup = context.getNoBackupFilesDir();
        File dir = noBackup != null ? new File(noBackup, APK_DIR) : null;

        return dir != null && (dir.isDirectory() || dir.mkdirs()) ? dir : null;
    }

    /**
     * The app is the latest: what a cut download of an update's apk left for its next try (see AppDownloadTask#downloadPackage)
     * isn't wanted any more. Off the caller's thread.
     */
    public void dropPart() {
        AsyncTask.THREAD_POOL_EXECUTOR.execute(() -> {
            File noBackup = mContext.getNoBackupFilesDir();

            if (noBackup != null && !mInProgress) {
                DownloadManager.dropPart(new File(new File(noBackup, APK_DIR), CURRENT_APK));
            }
        });
    }

    /**
     * Uses first available url in the list.
     */
    public void download(Uri[] downloadUris) {
        if (!mInProgress) {
            if (mDownloadTask == null) {
                mDownloadTask = new AppDownloadTask();
                mDownloadTask.execute(downloadUris);
            } else {
                Log.e(TAG, "DownloadTask not null. Strange...");
            }
        } else {
            Log.e(TAG, "Another downloading in progress. Canceling...");
        }
    }

    private class AppDownloadTask extends AsyncTask<Uri[],Void,String> {
        /**
         * Each URL tried, in order: what a failed download reports (see UpdateCheckException)
         */
        private final List<UpdateCheckException.Try> mTries = new ArrayList<>();

        @Override
        protected String doInBackground(Uri[]... args) {
            mInProgress = true;

            Uri[] uris = args[0];

            String path = null;
            for (Uri uri : uris) {
                if (URLUtil.isValidUrl(uri.toString())) {
                    path = downloadPackage(uri.toString());
                    // No room for it: the same from any server
                    if (path != null || isNotEnoughSpace())
                        break;
                } else {
                    mTries.add(new UpdateCheckException.Try(uri.toString(), 0, -1, null, -1, null,
                            new IllegalArgumentException("Not a valid URL")));
                }
            }

            return path;
        }

        @Override
        protected void onPostExecute(String path) {
            mLastTries = new ArrayList<>(mTries);

            if (path != null) {
                mListener.onApkDownloaded(path);
            } else {
                String msg = isNotEnoughSpace() ? "Not enough space for the update" : "Error while download. Install path is null";
                Log.e(TAG, msg);
                mListener.onDownloadError(new UpdateCheckException(UpdateCheckException.STAGE_APK, msg, mTries, null));
            }

            mInProgress = false;
            mDownloadTask = null;
        }

        private String downloadPackage(String uri) {
            long startMs = SystemClock.elapsedRealtime();
            File apkDir = getApkDir(mContext);
            if (apkDir == null) {
                mTries.add(new UpdateCheckException.Try(uri, 0, -1, null, -1, null,
                        new IllegalStateException("No dir to download to")));
                return null;
            }
            // The apk an older version kept in the cache (see APK_DIR): a download means it isn't the update wanted
            File cacheDir = FileHelpers.getCacheDir(mContext);
            if (cacheDir != null) {
                FileHelpers.delete(new File(cacheDir, CURRENT_APK));
            }
            File outputFile = new File(apkDir, CURRENT_APK);
            // A download that was cut leaves what it read in the file, and the next try of its URL asks for the rest only (see
            // DownloadManager#isPartKept). The apk has two servers: while the file keeps a part of the other one's, this one's
            // download goes beside it and takes its place once it's whole, so a part isn't lost to a try that's cut as well. Where
            // there's no room for both, the part goes and the download is to the file, as it was before parts were kept.
            long othersPartBytes = DownloadManager.getOthersPartBytes(outputFile, uri);
            if (othersPartBytes > 0) {
                InstallSpace beside = InstallSpace.forDownload(mContext, othersPartBytes, 0);

                if (beside != null && beside.isShort()) {
                    DownloadManager.dropPart(outputFile);
                    othersPartBytes = -1;
                }
            }
            boolean isBeside = othersPartBytes > 0;
            File target = isBeside ? new File(apkDir, NEXT_APK) : outputFile;
            String path = null;
            DownloadManager manager = null;
            Throwable error = null;
            String bodyStart = null;
            try {
                manager = new DownloadManager(mContext);
                MyRequest request = new MyRequest(Uri.parse(uri));
                request.setDestinationUri(Uri.fromFile(target));
                request.setResumable(!isBeside);
                // Not begun when there's no room for it and the installer's copies after it: the installer would fail with a
                // generic "App not installed" (SmartTube #6654), and a download that fills the storage takes the last of it. The
                // file it overwrites gives its space back, and a part it goes on from has its bytes read on the disk already: only
                // those, not the part's length, which counts the holes between them (see DownloadManager.SpaceCheck).
                request.setSpaceCheck((length, heldBytes) -> {
                    InstallSpace space = length > 0 ? InstallSpace.forDownload(mContext, length, heldBytes) : null;

                    if (space != null && space.isShort()) {
                        throw new NotEnoughSpaceException(space);
                    }
                });
                try {
                    long id = manager.enqueue(request);
                    int size = manager.getSizeForDownloadedFile(id);
                    Uri destination = manager.getUriForDownloadedFile(id);

                    if (destination != null) {
                        // It could be a web page instead of apk
                        if (size > mMinApkSizeBytes) {
                            if (!isBeside) {
                                path = destination.getPath();
                            } else if (DownloadManager.replacePart(target, outputFile)) {
                                path = outputFile.getPath();
                            } else {
                                error = new IllegalStateException("Downloaded, and not moved to " + outputFile.getName());
                                FileHelpers.delete(target);
                            }
                        } else { // do cleanup
                            if (manager.isCut()) {
                                // Why, and how far it got: "Cut, 25 KB/s or less after 61 s: 1433600 bytes". Kept for the next try
                                // (see DownloadManager#isPartKept): ", kept".
                                error = new IllegalStateException("Cut, " + manager.getCutReason() + ": " +
                                        manager.getReadBytes() + " bytes" + (manager.isPartKept() ? ", kept" : ""));
                            } else {
                                error = new IllegalStateException("Too small for an apk: " + size + " bytes, over " + mMinApkSizeBytes +
                                        " wanted");
                                bodyStart = readTextStart(destination.getPath());
                            }

                            if (!manager.isPartKept()) {
                                FileHelpers.delete(destination.getPath());
                            }
                        }
                    } else {
                        error = new IllegalStateException("Nothing downloaded");
                    }
                } catch (RuntimeException ex) { // 403 or something else
                    Log.d(TAG, ex.toString());
                    error = ex;

                    // What a download beside a part read isn't gone on from
                    if (isBeside) {
                        FileHelpers.delete(target);
                    }
                }
            } catch (IllegalStateException ex) { // CANNOT OBTAIN WRITE PERMISSIONS
                Log.e(TAG, ex.getMessage(), ex);
                error = ex;
            }

            mTries.add(new UpdateCheckException.Try(uri, manager != null ? manager.getHost() : null, SystemClock.elapsedRealtime() - startMs,
                    manager != null ? manager.getResponseCode() : -1, manager != null ? manager.getContentType() : null,
                    manager != null ? manager.getReadBytes() : -1, bodyStart, error));

            return path;
        }

        /**
         * The last try was refused for want of space (see #downloadPackage)
         */
        private boolean isNotEnoughSpace() {
            return !mTries.isEmpty() && NotEnoughSpaceException.find(mTries.get(mTries.size() - 1).error) != null;
        }
    }

    /**
     * Of a file downloaded instead of the apk, its start when it's text (e.g. an error page): null when it isn't, or can't be read
     */
    @Nullable
    private static String readTextStart(String path) {
        byte[] buffer = new byte[UpdateCheckException.BODY_START_CHARS * 4];
        int length = 0;

        try (InputStream in = new FileInputStream(path)) {
            int read;

            while (length < buffer.length && (read = in.read(buffer, length, buffer.length - length)) != -1) {
                length += read;
            }
        } catch (IOException e) {
            return null;
        }

        for (int i = 0; i < length; i++) {
            if (buffer[i] == 0) {
                return null; // binary
            }
        }

        return UpdateCheckException.bodyStart(new String(buffer, 0, length, StandardCharsets.UTF_8));
    }

    /**
     * Of the last download, each URL tried, in order
     */
    public List<UpdateCheckException.Try> getLastTries() {
        return mLastTries;
    }

    public boolean isInProgress() {
        return mInProgress;
    }
}
