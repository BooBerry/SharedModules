package com.liskovsoft.appupdatechecker2.core;

import android.content.Context;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.URLUtil;

import androidx.annotation.Nullable;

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
                    if (path != null)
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
                String msg = "Error while download. Install path is null";
                Log.e(TAG, msg);
                mListener.onDownloadError(new UpdateCheckException(UpdateCheckException.STAGE_APK, msg, mTries, null));
            }

            mInProgress = false;
            mDownloadTask = null;
        }

        private String downloadPackage(String uri) {
            long startMs = SystemClock.elapsedRealtime();
            File cacheDir = FileHelpers.getCacheDir(mContext);
            if (cacheDir == null) {
                mTries.add(new UpdateCheckException.Try(uri, 0, -1, null, -1, null,
                        new IllegalStateException("No cache dir to download to")));
                return null;
            }
            File outputFile = new File(cacheDir, CURRENT_APK);
            String path = null;
            DownloadManager manager = null;
            Throwable error = null;
            String bodyStart = null;
            try {
                manager = new DownloadManager(mContext);
                MyRequest request = new MyRequest(Uri.parse(uri));
                request.setDestinationUri(Uri.fromFile(outputFile));
                try {
                    long id = manager.enqueue(request);
                    int size = manager.getSizeForDownloadedFile(id);
                    Uri destination = manager.getUriForDownloadedFile(id);

                    if (destination != null) {
                        // It could be a web page instead of apk
                        if (size > mMinApkSizeBytes) {
                            path = destination.getPath();
                        } else { // do cleanup
                            if (manager.isCut()) {
                                // Why, and how far it got: "Cut, 25 KB/s or less after 61 s: 1433600 bytes"
                                error = new IllegalStateException("Cut, " + manager.getCutReason() + ": " +
                                        manager.getReadBytes() + " bytes");
                            } else {
                                error = new IllegalStateException("Too small for an apk: " + size + " bytes, over " + mMinApkSizeBytes +
                                        " wanted");
                                bodyStart = readTextStart(destination.getPath());
                            }

                            FileHelpers.delete(destination.getPath());
                        }
                    } else {
                        error = new IllegalStateException("Nothing downloaded");
                    }
                } catch (RuntimeException ex) { // 403 or something else
                    Log.d(TAG, ex.toString());
                    error = ex;
                }
            } catch (IllegalStateException ex) { // CANNOT OBTAIN WRITE PERMISSIONS
                Log.e(TAG, ex.getMessage(), ex);
                error = ex;
            }

            mTries.add(new UpdateCheckException.Try(uri, SystemClock.elapsedRealtime() - startMs,
                    manager != null ? manager.getResponseCode() : -1, manager != null ? manager.getContentType() : null,
                    manager != null ? manager.getReadBytes() : -1, bodyStart, error));

            return path;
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
