package com.liskovsoft.appupdatechecker2.core;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager.NameNotFoundException;
import android.net.Uri;
import android.os.AsyncTask;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import com.liskovsoft.appupdatechecker2.UpdateCheckException;
import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager;
import com.liskovsoft.appupdatechecker2.other.downloadmanager.DownloadManager.MyRequest;
import com.liskovsoft.sharedutils.locale.LocaleUtility;
import com.liskovsoft.sharedutils.mylogger.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.TreeMap;

import com.liskovsoft.appupdatechecker2.utils.StreamUtils;

/**
 * A fairly simple non-Market app update checker. Give it a URL pointing to a JSON file
 * and it will compare its version (from the manifest file) to the versions listed in the JSON.
 * If there are newer version(s), it will provide the changelog between the installed version
 * and the latest version. The updater compares the versionName (e.g. 32.56.3), dot-separated numbers;
 * versionCode is optional and only passed on.
 *
 * While you can create your own OnAppUpdateListener to listen for new updates, OnUpdateDialog is
 * a handy implementation that displays a Dialog with a bulleted list and a button to do the upgrade.
 *
 * The JSON format looks like this:
 * <pre>
 * {
 * "package": {
 * "downloadUrl": "http://locast.mit.edu/connects/lcc.apk"
 * },
 *
 * "1.4.3": {
 * "versionCode": 6,
 * "changelog": ["New automatic update checker", "Improved template interactions"]
 * "changelog_ru": ["Новая система проверки оьновлений", "Улучшенное взаимодействие шаблонов"]
 * },
 * "1.4.2": {
 * "versionCode": 5,
 * "changelog": ["fixed crash when saving cast"]
 * }
 * }
 * </pre>
 *
 * @author <a href="mailto:spomeroy@mit.edu">Steve Pomeroy</a>
 */
public class AppVersionChecker {
    private final static String TAG = AppVersionChecker.class.getSimpleName();
    private String mCurrentVersionName;
    private JSONObject mVersionInfo;
    private final Context mContext;
    private boolean mInProgress;
    private final AppVersionCheckerListener mListener;

    @SuppressWarnings("deprecation")
    public AppVersionChecker(Context context, AppVersionCheckerListener listener) {
        mContext = context;
        mListener = listener;

        try {
            mCurrentVersionName = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (final NameNotFoundException e) {
            String msg = "Cannot get version for self!";
            Log.e(TAG, msg);
            mListener.onCheckError(new IllegalStateException(msg));
        }
    }

    /**
     * Checks for updates regardless of when the last check happened or if checking for updates is enabled.<br/>
     * URL pointing to a JSON file with the update list <br/>
     * @param versionListUrls url array, tests url by access, first worked is used
     */
    public void checkForUpdates(Uri[] versionListUrls) {
        Log.d(TAG, "Checking for updates...");

        if (mInProgress) {
            Log.e(TAG, "Another update is running. Cancelling...");
            return;
        }

        if (versionListUrls == null || versionListUrls.length == 0) {
            Log.w(TAG, "Supplied url update list is null or empty");
        } else if (mJsonUpdateTask == null) {
            mListener.processDownloadUrls(versionListUrls);

            mJsonUpdateTask = new GetVersionJsonTask();
            mJsonUpdateTask.execute(versionListUrls);
        } else {
            String msg = "checkForUpdates() called while already checking for updates. Ignoring...";
            Log.e(TAG, msg);
            mListener.onCheckError(new IllegalStateException(msg));
        }
    }

    // why oh why is the JSON API so poorly integrated into java?
    @SuppressWarnings("unchecked")
    private void triggerFromJson(JSONObject jo) throws JSONException {

        final ArrayList<String> changelog = new ArrayList<String>();
        // The same changes, each version's apart under its name, in the same order
        final LinkedHashMap<String, List<String>> changelogByVersion = new LinkedHashMap<>();

        // keep a sorted map of versionName to the version information objects.
        // Most recent is at the top.
        final TreeMap<String, JSONObject> versionMap = new TreeMap<String, JSONObject>(new Comparator<String>() {
            public int compare(String object1, String object2) {
                return compareVersions(object2, object1);
            }
        });

        JSONObject packageInfo = null;

        for (final Iterator<String> i = jo.keys(); i.hasNext(); ) {
            final String versionName = i.next();
            if (versionName.equals("package")) {
                packageInfo = jo.getJSONObject(versionName);
                continue;
            }
            final JSONObject versionInfo = jo.getJSONObject(versionName);
            versionInfo.put("versionName", versionName);

            versionMap.put(versionName, versionInfo);
        }

        if (versionMap.isEmpty()) {
            throw new JSONException("No versions in the update manifest");
        }

        // Its download URLs: a manifest without them has nothing to download, and the ones of a check before aren't its
        if (packageInfo == null) {
            throw new JSONException("No package in the update manifest");
        }

        mVersionInfo = packageInfo;

        final String latestVersionName = versionMap.firstKey();
        final int latestVersionNumber = versionMap.get(latestVersionName).optInt("versionCode", 0);

        final Uri[] downloadUrls;
        final String abiUrlsKey = findAbiUrlsKey(mVersionInfo, Build.SUPPORTED_ABIS);

        if (abiUrlsKey != null) {
            JSONArray urls = mVersionInfo.getJSONArray(abiUrlsKey);
            downloadUrls = parse(urls);
        } else if (mVersionInfo.has("downloadUrlList")) {
            JSONArray urls = mVersionInfo.getJSONArray("downloadUrlList");
            downloadUrls = parse(urls);
        } else {
            String url = mVersionInfo.getString("downloadUrl");
            downloadUrls = new Uri[]{Uri.parse(url)};
        }

        if (downloadUrls != null) {
            mListener.processDownloadUrls(downloadUrls);
        }

        final int comparison = compareVersions(mCurrentVersionName, latestVersionName);

        if (comparison > 0) {
            Log.d(TAG, "We're newer than the latest published version (" + latestVersionName + "). Living in the future...");
            mListener.onChangelogReceived(true, latestVersionName, latestVersionNumber, null, null, downloadUrls);
            return;
        }

        if (comparison == 0) {
            Log.d(TAG, "We're at the latest version (" + mCurrentVersionName + ")");
            mListener.onChangelogReceived(true, latestVersionName, latestVersionNumber, null, null, downloadUrls);
            return;
        }

        // construct the changelog. Newest entries are at the top.
        for (final Entry<String, JSONObject> version : versionMap.headMap(mCurrentVersionName).entrySet()) {
            final JSONObject versionInfo = version.getValue();

            JSONArray versionChangelog = versionInfo.optJSONArray("changelog_" + LocaleUtility.getCurrentLanguage(mContext));

            if (versionChangelog == null) {
                versionChangelog = versionInfo.optJSONArray("changelog");
            }

            if (versionChangelog != null) {
                final List<String> versionChanges = new ArrayList<>();
                final int len = versionChangelog.length();
                for (int i = 0; i < len; i++) {
                    versionChanges.add(versionChangelog.getString(i));
                }

                changelog.addAll(versionChanges);

                // A version without changes has no heading of its own
                if (!versionChanges.isEmpty()) {
                    changelogByVersion.put(version.getKey(), versionChanges);
                }
            }
        }

        mListener.onChangelogReceived(false, latestVersionName, latestVersionNumber, changelog, changelogByVersion, downloadUrls);
    }

    /**
     * Compares versions like 32.56.3 part by part as numbers: 32.56.10 is newer than 32.56.9, and 32.56 is the same as
     * 32.56.0. A part's leading digits count (3-beta is 3), a part without them is 0, and so is a null version.
     */
    static int compareVersions(String version1, String version2) {
        String[] parts1 = version1 != null ? version1.trim().split("\\.") : new String[0];
        String[] parts2 = version2 != null ? version2.trim().split("\\.") : new String[0];

        for (int i = 0; i < Math.max(parts1.length, parts2.length); i++) {
            long part1 = i < parts1.length ? leadingNumber(parts1[i]) : 0;
            long part2 = i < parts2.length ? leadingNumber(parts2[i]) : 0;

            if (part1 != part2) {
                return part1 < part2 ? -1 : 1;
            }
        }

        return 0;
    }

    private static long leadingNumber(String part) {
        int end = 0;
        while (end < part.length() && end < 18 && Character.isDigit(part.charAt(end))) {
            end++;
        }

        return end == 0 ? 0 : Long.parseLong(part.substring(0, end));
    }

    /**
     * The key of the package's download URLs for the device: of the first of its ABIs with some. Not of its primary ABI alone: an
     * x86_64 device can run the arm64-v8a apk (Android_TV_36) or the x86 one, while downloadUrlList's, for any other device, may
     * not install there. Null when none of its ABIs has some.
     *
     * @param abis the device's, most preferred first (Build#SUPPORTED_ABIS)
     */
    @Nullable
    static String findAbiUrlsKey(JSONObject packageInfo, String[] abis) {
        for (String abi : abis) {
            String key = "downloadUrlList_" + abi;

            if (packageInfo.has(key)) {
                return key;
            }
        }

        return null;
    }

    private Uri[] parse(JSONArray urls) {
        List<Uri> res = new ArrayList<>();
        for (int i = 0; i < urls.length(); i++) {
            String url = null;
            try {
                url = urls.getString(i);
            } catch (JSONException e) {
                e.printStackTrace();
            }

            if (url != null)
                res.add(Uri.parse(url));
        }
        return res.toArray(new Uri[] {});
    }

    private class VersionCheckException extends Exception {
        private static final long serialVersionUID = 397593559982487816L;

        public VersionCheckException(String msg) {
            super(msg);
        }
    }

    /**
     * Send off an intent to start the download of the app.
     */
    public void startUpgrade() {
        try {
            final Uri downloadUri = Uri.parse(mVersionInfo.getString("downloadUrl"));
            mContext.startActivity(new Intent(Intent.ACTION_VIEW, downloadUri));
        } catch (final JSONException e) {
            e.printStackTrace();
        }
    }

    private GetVersionJsonTask mJsonUpdateTask;

    private class GetVersionJsonTask extends AsyncTask<Uri[], Integer, JSONObject> {
        /**
         * Each URL tried, in order: what a failed check reports (see UpdateCheckException)
         */
        private final List<UpdateCheckException.Try> mTries = new ArrayList<>();
        /**
         * Of the manifest read: its start is reported when it isn't one after all (see #onPostExecute)
         */
        @Nullable
        private String mBody;

        @Override
        protected void onProgressUpdate(Integer... values) {
            Log.d(TAG, "update check progress: " + values[0]);
            super.onProgressUpdate(values);
        }

        @Override
        protected JSONObject doInBackground(Uri[]... params) {
            mInProgress = true;
            publishProgress(0);

            final Uri[] urls = params[0];
            JSONObject jo = null;

            publishProgress(50);

            for (Uri url : urls) {
                jo = getJSON(url);
                if (jo != null)
                    break;
            }

            return jo;
        }

        private JSONObject getJSON(Uri url) {
            long startMs = SystemClock.elapsedRealtime();
            DownloadManager manager = null;
            String body = null;
            long bytes = -1;

            try {
                manager = new DownloadManager(mContext);
                MyRequest request = new MyRequest(url);
                long reqId = manager.enqueue(request);

                try (InputStream content = manager.getStreamForDownloadedFile(reqId)) {
                    if (content == null) {
                        throw new IOException("No response body");
                    }

                    byte[] data = StreamUtils.inputStreamToBytes(content);
                    bytes = data.length;
                    body = new String(data, StandardCharsets.UTF_8);
                }

                JSONObject jo = new JSONObject(body);
                mTries.add(newTry(url, startMs, manager, bytes, null, null));
                mBody = body;

                return jo;
            } catch (final Exception ex) {
                // IllegalStateException | IllegalArgumentException | JSONException | SocketTimeoutException |
                // SocketException | StreamResetException | SSLException | ProtocolException
                Log.e(TAG, ex.getMessage(), ex);
                // A body read that isn't JSON: its start tells what answered (e.g. a captive portal's page, a 404's text)
                mTries.add(newTry(url, startMs, manager, bytes, UpdateCheckException.bodyStart(body), ex));
            } finally {
                publishProgress(100);
            }

            return null;
        }

        private UpdateCheckException.Try newTry(Uri url, long startMs, @Nullable DownloadManager manager, long bytes,
                                                @Nullable String bodyStart, @Nullable Throwable error) {
            return new UpdateCheckException.Try(url.toString(), manager != null ? manager.getHost() : null,
                    SystemClock.elapsedRealtime() - startMs,
                    manager != null ? manager.getResponseCode() : -1, manager != null ? manager.getContentType() : null, bytes,
                    bodyStart, error);
        }

        @Override
        protected void onPostExecute(JSONObject result) {
            if (result != null) {
                try {
                    triggerFromJson(result);
                } catch (final JSONException e) {
                    String msg = "Error in JSON version file.";
                    Log.e(TAG, msg, e);
                    // JSON, but not a manifest: the try that read it failed after all
                    List<UpdateCheckException.Try> tries = new ArrayList<>(mTries);
                    int last = tries.size() - 1;
                    tries.set(last, tries.get(last).withError(e, UpdateCheckException.bodyStart(mBody)));
                    mListener.onCheckError(new UpdateCheckException(UpdateCheckException.STAGE_MANIFEST, msg, tries, null));
                }
            } else {
                mListener.onCheckError(new UpdateCheckException(UpdateCheckException.STAGE_MANIFEST, "Update manifest not read", mTries, null));
            }

            mInProgress = false;
            mJsonUpdateTask = null;
        }
    }

    public boolean isInProgress() {
        return mInProgress;
    }
}
