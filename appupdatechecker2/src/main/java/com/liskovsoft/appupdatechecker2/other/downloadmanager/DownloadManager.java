package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.Uri;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.helpers.FileHelpers;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.okhttp.OkHttpManager;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.OkHttpClient.Builder;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import okio.Source;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Progress listener example:
 * <pre>{@code
 * final ProgressListener progressListener = new ProgressListener() {
 *     @Override
 *     public void update(long bytesRead, long contentLength, boolean done) {
 *         System.out.println(bytesRead);
 *         System.out.println(contentLength);
 *         System.out.println(done);
 *         System.out.format("%d%% done\n", (100 * bytesRead) / contentLength);
 *     }
 * };
 * MyRequest.setProgressListener(progressListener);
 * }</pre>
 */
public final class DownloadManager {
    private static final String TAG = DownloadManager.class.getSimpleName();
    private static final int NUM_TRIES = 10;
    private final Context mContext;
    private final OkHttpClient mClient;
    private MyRequest mRequest;
    private long mRequestId;
    private InputStream mResponseStream;
    private int mTotalLen = 0;
    /**
     * Of the body, read to the file: as mTotalLen, but kept when the download is cut (see #isCut)
     */
    private long mReadBytes = -1;
    private boolean mIsCut;
    private int mResponseCode = -1;
    @Nullable
    private String mContentType;
    /**
     * See #getHost
     */
    @Nullable
    private String mHost;
    /**
     * Of the server's answer to the last request: the file's size, -1 when it didn't say
     */
    private long mContentLength = -1;
    private Uri mFileUri;
    /**
     * The longest a download to a file may take, whatever its pace (see #isToCut)
     */
    private static final long MAX_DOWN_TIME_MS = 15 * 60 * 1_000;
    /**
     * A download is first judged by its pace this long after it began, and cut when it came slower than MIN_BYTES_PER_SECOND all in
     * all (see #isToCut): one that crawls, not one that's merely slow. It was cut at a minute whatever it had read: a 40 MB APK
     * never came on a line under 5.5 Mbps, and each try began at zero again. electriceel 5TPG8ZKT #1-#3 and HEXKTBTN #1 (China, 6-10 MB
     * read at 0.8-1.3 Mbps), ZN893J9B #111 (UK, 40.4 MB at 4.9 Mbps, a megabyte short), 7QTBFA8C #7 (India, 10.9 MB at 1.4 Mbps): six
     * downloads cut on four devices, every one still reading. A request that stops reading altogether ends on its read timeout.
     */
    private static final long SLOW_DOWN_CHECK_MS = 60 * 1_000;
    private static final long MIN_BYTES_PER_SECOND = 25 * 1024;
    /**
     * A download still going on one connection this long after it began reads the rest over several (see RangeDownloader), if the
     * server gave the file's size and answers ranges: the connections' paces may add up where the one's didn't make it. Where it
     * can't, the pace judgment above is the one connection's, as before. The judgment of the connections' pace is theirs, after the
     * same SLOW_DOWN_CHECK_MS (see #describeParallelCut).
     */
    private static final long PARALLEL_AFTER_MS = 60 * 1_000;
    /**
     * Why the download was cut (see #isCut), e.g. "25 KB/s or less after 60 s", null when it wasn't
     */
    @Nullable
    private String mCutReason;
    /**
     * Of the server's answer the file is read from: what tells its file from another one (see DownloadPart#pickValidator), null when
     * it gave nothing to
     */
    @Nullable
    private String mValidator;
    /**
     * What the download left in its file is kept for the next try (see #isPartKept)
     */
    private boolean mIsPartKept;
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/91.0.4472.114 Safari/537.36";
    private static final String ACCEPT_CONTENT = "*/*";
    private final Map<String, String> mHeaders = new HashMap<>();

    public DownloadManager(Context context) {
        mContext = context;
        mClient = createOkHttpClient();
        mHeaders.put("User-Agent", USER_AGENT);
        mHeaders.put("Accept", ACCEPT_CONTENT);
    }

    private void doDownload() {
        if (!isNetworkAvailable()) {
            MessageHelpers.showMessage(mContext, "Internet connection not available!");
        }

        String url = mRequest.mDownloadUri.toString();

        Log.d(TAG, "Starting download %s...", url);

        if (resumePart(url)) {
            return;
        }

        Response response = OkHttpManager.instance().doRequest(url, mClient, mHeaders);

        if (response == null || response.body() == null) {
            throw new IllegalStateException("Error: bad response");
        }

        // What answered: a failed download's report tells a 404 or a captive portal's page from the network failing
        mResponseCode = response.code();
        MediaType contentType = response.body().contentType();
        mContentType = contentType != null ? contentType.toString() : response.header("Content-Type");
        mContentLength = response.body().contentLength();
        // Only of the file itself: an error's page isn't gone on from
        mValidator = response.isSuccessful() ? DownloadPart.pickValidator(response.header("ETag"), response.header("Last-Modified")) : null;

        mResponseStream = new BufferedInputStream(response.body().byteStream());

        if (mRequest.mSpaceCheck != null) {
            try {
                // From the start: what the file holds goes as it's written over (see #streamToFile)
                mRequest.mSpaceCheck.check(mContentLength, getHeldBytes());
            } catch (RuntimeException e) {
                // Not read: its connection let go of
                FileHelpers.closeStream(mResponseStream);
                mResponseStream = null;
                throw e;
            }
        }

        if (mRequest.mDestinationUri != null) {
            // NOTE: actual downloading is happen when reading the stream to file
            mFileUri = streamToFile(mResponseStream, getDestination());
        }
    }

    //private void doDownload() {
    //    if (!isNetworkAvailable()) {
    //        MessageHelpers.showMessage(mContext, "Internet connection not available!");
    //    }
    //
    //    String url = mRequest.mDownloadUri.toString();
    //
    //    Response response = OkHttpHelpers.doOkHttpRequest(url, mClient);
    //
    //    if (response == null || response.body() == null) {
    //        throw new IllegalStateException("Error: bad response");
    //    }
    //
    //    try {
    //        // NOTE: actual downloading is going here (while reading a stream)
    //        mResponseStream = new ByteArrayInputStream(response.body().bytes());
    //    } catch (IOException ex) {
    //        throw new IllegalStateException(ex);
    //    }
    //}

    private void doDownload2() {
        if (!isNetworkAvailable()) {
            MessageHelpers.showMessage(mContext, "Internet connection not available!");
        }

        String url = mRequest.mDownloadUri.toString();

        Request request = new Request.Builder()
                .url(url)
                .build();

        for (int tries = NUM_TRIES; tries > 0; tries--) {
            try {
                Response response = mClient.newCall(request).execute();
                if (!response.isSuccessful()) throw new IllegalStateException("Unexpected code " + response);

                // NOTE: actual downloading is going here (while reading a stream)
                mResponseStream = new ByteArrayInputStream(response.body().bytes());
                break; // no exception is thrown - job is done
            } catch (SocketTimeoutException | UnknownHostException ex) {
                if (tries == 1) // swallow num times
                    throw new IllegalStateException(ex);
            } catch (IOException | RuntimeException ex) {
                throw new IllegalStateException(ex);
            }
        }

    }

    private OkHttpClient createOkHttpClient() {
        Interceptor intercept = new Interceptor() {
            @Override
            public Response intercept(Chain chain) throws IOException {
                Response originalResponse = chain.proceed(chain.request());
                HttpUrl next = getRedirect(originalResponse);

                if (next != null) {
                    mHost = next.host();
                }

                return originalResponse.newBuilder().body(new ProgressResponseBody(originalResponse.body(), mRequest.mProgressListener)).build();
            }
        };

        //Builder builder = new OkHttpClient.Builder()
        //        .addNetworkInterceptor(intercept);
        //
        //OkHttpCommons.setupBuilder(builder);

        Builder builder = OkHttpManager.instance().getClient().newBuilder()
                .addNetworkInterceptor(intercept);

        return builder.build();
    }

    /**
     * For a network interceptor: where the answer sends the request next, null when it isn't a redirect. It's to be noted from the
     * redirect, as the interceptor isn't called for a server that can't be reached.
     */
    @Nullable
    static HttpUrl getRedirect(Response response) {
        String location = response.isRedirect() ? response.header("Location") : null;

        return location != null ? response.request().url().resolve(location) : null;
    }

    private Uri streamToFile(InputStream is, Uri destination) {
        if (destination == null) {
            return null;
        }

        FileOutputStream fos = null;
        int totalLen = 0;

        try {
            long downStartTimeMs = System.currentTimeMillis();

            // A part kept in the file isn't gone on from (see #resumePart): the file is this download's from here, so its note goes first
            DownloadPart.delete(new File(destination.getPath()));
            fos = new FileOutputStream(destination.getPath());

            byte[] buffer = new byte[1024];
            int len1;
            boolean parallelTried = false;
            while ((len1 = is.read(buffer)) != -1) {
                totalLen += len1;
                fos.write(buffer, 0, len1);

                long elapsedMs = System.currentTimeMillis() - downStartTimeMs;

                if (!parallelTried && elapsedMs > PARALLEL_AFTER_MS) {
                    parallelTried = true;

                    if (readRestInParallel(is, destination, totalLen, downStartTimeMs)) {
                        return destination;
                    }
                }

                String cutReason = describeCut(elapsedMs, totalLen);

                if (cutReason != null) {
                    // Oops. Downloading is taken too much time. Cancelling...
                    mReadBytes = totalLen;
                    mIsCut = true;
                    mCutReason = cutReason;
                    keepPart(destination, restFrom(totalLen));
                    totalLen = 0;
                    break;
                }
            }

            if (!mIsCut) {
                mReadBytes = totalLen;
            }

            mTotalLen = totalLen;
        } catch (IOException ex) {
            // A connection that broke: what the file has is gone on from as a cut one's is. As much as was written: the last read may
            // not have been.
            if (!mIsCut && fos != null) {
                keepPart(destination, restFrom(Math.min(totalLen, new File(destination.getPath()).length())));
            }

            throw new IllegalStateException(ex);
        } finally {
            FileHelpers.closeStream(fos);
            FileHelpers.closeStream(is);
        }

        return destination;
    }

    /**
     * The rest of the file read over several connections (see RangeDownloader), from where the one connection got to. It's tried once,
     * when the download has taken PARALLEL_AFTER_MS.
     *
     * @param is        the one connection's: let go of when the server answered a range with its bytes
     * @param readBytes written to the file by the one connection
     * @return whether the download ended here: done (see #getReadBytes), or cut (see #isCut). False when it isn't tried (the server
     * didn't say the file's size, or the rest is short) or can't be (the server doesn't answer ranges): the one connection goes on.
     * @throws IllegalStateException when even one connection of the last stage failed: the file has what was read, see #getReadBytes
     */
    private boolean readRestInParallel(InputStream is, Uri destination, long readBytes, long downStartTimeMs) {
        if (mContentLength <= 0 || mContentLength > Integer.MAX_VALUE || !RangeDownloader.worthSplitting(mContentLength - readBytes)) {
            return false;
        }

        long parallelStartMs = System.currentTimeMillis();
        RangeDownloader rest = new RangeDownloader(newRangeClient(), mRequest.mDownloadUri.toString(), mHeaders,
                new File(destination.getPath()), mContentLength, (writtenBytes, connections) -> {
            long nowMs = System.currentTimeMillis();
            String reason = describeParallelCut(nowMs - downStartTimeMs, nowMs - parallelStartMs, writtenBytes);

            return reason != null ? reason + " on " + connections + (connections == 1 ? " connection" : " connections") : null;
        });

        if (!rest.start(readBytes)) {
            Log.d(TAG, "The server doesn't answer ranges, going on with one connection: %s", rest.getTrail());
            return false;
        }

        Log.d(TAG, "Reading the last %s bytes of %s over %s connections after %s s", mContentLength - readBytes, mContentLength,
                RangeDownloader.CONNECTIONS[0], (parallelStartMs - downStartTimeMs) / 1_000);
        // The server answers ranges: the one connection isn't needed any more
        FileHelpers.closeStream(is);

        finishRest(rest, destination, readBytes);

        return true;
    }

    /**
     * One connection to each request (HTTP/1.1; HTTP/2 would carry all of them on one) and none of the progress interceptor's
     */
    private static OkHttpClient newRangeClient() {
        return OkHttpManager.instance().getClient().newBuilder()
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .build();
    }

    /**
     * The ranges begun (see RangeDownloader#start) are read to their end: done (see #getReadBytes), or cut (see #isCut). What a cut or
     * a failure leaves in the file is kept for the next try where it can be (see #keepPart).
     *
     * @param hadBytes of the file before the ranges: the one connection's, or a part's of a try before
     * @throws IllegalStateException when even one connection of the last stage failed: the file has what was read, see #getReadBytes
     */
    private void finishRest(RangeDownloader rest, Uri destination, long hadBytes) {
        String cutReason;

        try {
            cutReason = rest.finish();
        } catch (RuntimeException e) {
            mReadBytes = hadBytes + rest.getWritten();
            mHost = rest.getHost();
            Log.d(TAG, "The last connection failed (%s): %s", e.getMessage(), rest.getTrail());

            // It has holes where the ranges that weren't read go: kept with a note of them, or not at all
            if (!keepPart(destination, rest.getUnfinished())) {
                FileHelpers.delete(destination.getPath());
            }

            throw e;
        }

        if (!rest.getTrail().isEmpty()) {
            Log.d(TAG, "Connections that failed on the way: %s", rest.getTrail());
        }

        if (cutReason != null) {
            mReadBytes = hadBytes + rest.getWritten();
            mIsCut = true;
            mCutReason = cutReason;
            mTotalLen = 0;
            keepPart(destination, rest.getUnfinished());
        } else {
            mReadBytes = mContentLength;
            mTotalLen = (int) mContentLength;
            DownloadPart.delete(new File(destination.getPath()));
        }
    }

    /**
     * The rest of a download a try before left a part of (see DownloadPart): its ranges are asked of the same URL over several
     * connections (see RangeDownloader), each with an If-Range of what told the server's file then. electriceel F5D7BVNY #29, #42: an
     * apk cut at 1.0-2.4 MB after a minute at 16-21 KB/s, and every try began at zero.
     *
     * @return whether the download ended here: done (see #getReadBytes), or cut again (see #isCut), its part kept for the try after.
     * False when the file has no part of this URL's, or the server didn't answer the first range with its bytes (its file changed,
     * so it sent the whole one, or it doesn't do ranges): the download begins at zero, as before.
     * @throws IllegalStateException when even one connection of the last stage failed (its message names the server), or there's no
     * room (see MyRequest#setSpaceCheck)
     */
    private boolean resumePart(String url) {
        Uri destination = mRequest.mDestinationUri;

        if (!mRequest.mIsResumable || destination == null || destination.getPath() == null) {
            return false;
        }

        File file = new File(destination.getPath());
        DownloadPart part = DownloadPart.load(file);

        if (part == null || !part.url.equals(url) || part.totalBytes > Integer.MAX_VALUE) {
            return false;
        }

        if (mRequest.mSpaceCheck != null) {
            // The bytes read are on the disk already, the holes between them aren't (see DownloadPart#getHeldBytes)
            mRequest.mSpaceCheck.check(part.totalBytes, part.getKeptBytes());
        }

        long startMs = System.currentTimeMillis();
        Map<String, String> headers = new HashMap<>(mHeaders);
        headers.put("If-Range", part.validator);
        RangeDownloader rest = new RangeDownloader(newRangeClient(), url, headers, file, part.totalBytes, (writtenBytes, connections) -> {
            // The whole try is the connections': their pace and the download's time are one
            String reason = describeCut(System.currentTimeMillis() - startMs, writtenBytes);

            return reason != null ? reason + " on " + connections + (connections == 1 ? " connection" : " connections") : null;
        });

        if (!rest.start(part.rest)) {
            Log.d(TAG, "The part kept of %s bytes isn't gone on from, downloading from the start: %s", part.getKeptBytes(), rest.getTrail());
            return false;
        }

        long keptBytes = part.getKeptBytes();
        Log.d(TAG, "Going on from the %s bytes kept of %s", keptBytes, part.totalBytes);
        mContentLength = part.totalBytes;
        mValidator = part.validator;
        // The answer to the first range, of the server the part is of: a try's report tells one that went on from a part by it
        mResponseCode = 206;
        mHost = rest.getHost();
        mFileUri = destination;
        finishRest(rest, destination, keptBytes);

        return true;
    }

    /**
     * From there to the file's end, as the ranges not read yet (see DownloadPart)
     */
    private List<long[]> restFrom(long readBytes) {
        List<long[]> rest = new ArrayList<>();

        if (mContentLength > readBytes) {
            rest.add(new long[]{readBytes, mContentLength});
        }

        return rest;
    }

    /**
     * What the download left in its file is noted for the next try of its URL (see DownloadPart), when the request asks for it (see
     * MyRequest#setResumable) and the server told its file's size and something to tell the file by
     *
     * @return whether it's kept: the file isn't the caller's to delete then
     */
    private boolean keepPart(Uri destination, List<long[]> rest) {
        mIsPartKept = mRequest.mIsResumable && destination.getPath() != null && mContentLength > 0 && mContentLength <= Integer.MAX_VALUE
                && DownloadPart.save(new File(destination.getPath()), mRequest.mDownloadUri.toString(), mContentLength, mValidator, rest);

        return mIsPartKept;
    }

    //private Uri streamToFile(InputStream is, Uri destination) {
    //    if (destination == null) {
    //        return null;
    //    }
    //
    //    FileOutputStream fos = null;
    //
    //    try {
    //        fos = new FileOutputStream(destination.getPath());
    //
    //        byte[] buffer = new byte[1024];
    //        int len1;
    //        int totalLen = 0;
    //        while ((len1 = is.read(buffer)) != -1) {
    //            totalLen += len1;
    //            fos.write(buffer, 0, len1);
    //        }
    //
    //        mTotalLen = totalLen;
    //    } catch (IOException ex) {
    //        throw new IllegalStateException(ex);
    //    } finally {
    //        FileHelpers.closeStream(fos);
    //        FileHelpers.closeStream(is);
    //    }
    //
    //    return destination;
    //}

    /**
     * What the file downloaded to holds on the disk now (see DownloadPart#getHeldBytes), 0 for none
     */
    private long getHeldBytes() {
        Uri destination = mRequest.mDestinationUri;

        return destination != null && destination.getPath() != null ? DownloadPart.getHeldBytes(new File(destination.getPath())) : 0;
    }

    private Uri getDestination() {
        if (mRequest.mDestinationUri != null) {
            return mRequest.mDestinationUri;
        }

        File cacheDir = FileHelpers.getCacheDir(mContext);

        if (cacheDir == null) {
            return null;
        }

        File outputFile = new File(cacheDir, "tmp_file");
        return Uri.fromFile(outputFile);
    }

    public long enqueue(MyRequest request) {
        mFileUri = null;
        mTotalLen = 0;
        mReadBytes = -1;
        mIsCut = false;
        mResponseCode = -1;
        mContentType = null;
        mHost = request.mDownloadUri.getHost();
        mContentLength = -1;
        mCutReason = null;
        mValidator = null;
        mIsPartKept = false;
        mRequest = request;
        mRequestId = new Random().nextLong();

        doDownload();

        return mRequestId;
    }

    //public long enqueue(MyRequest request) {
    //    mFileUri = null;
    //    mRequest = request;
    //    mRequestId = new Random().nextLong();
    //
    //    doDownload();
    //
    //    if (mRequest.mDestinationUri != null) {
    //        mFileUri = streamToFile(mResponseStream, getDestination());
    //    }
    //
    //    return mRequestId;
    //}

    public void remove(long downloadId) {
        mClient.dispatcher().cancelAll();
    }

    public Uri getUriForDownloadedFile(long requestId) {
        if (mFileUri == null) {
            mFileUri = streamToFile(mResponseStream, getDestination());
        }

        return mFileUri;
    }

    /**
     * Length in bytes of the file that obtained via {@link #getUriForDownloadedFile(long)}
     * @param requestId unique request id
     * @return length of the file in bytes
     */
    public int getSizeForDownloadedFile(long requestId) {
        return mTotalLen;
    }

    public InputStream getStreamForDownloadedFile(long requestId) {
        return mResponseStream;
    }

    /**
     * Of the server's answer to the last request, -1 when none came
     */
    public int getResponseCode() {
        return mResponseCode;
    }

    /**
     * Of the server's answer to the last request, null when none came or it had none
     */
    @Nullable
    public String getContentType() {
        return mContentType;
    }

    /**
     * Of the server the last request ended at, which answered it or failed: after a redirect it isn't the URL's. GitHub's release
     * files are on release-assets.githubusercontent.com, and a network may block that one only. Null when there was no request.
     */
    @Nullable
    public String getHost() {
        return mHost;
    }

    /**
     * Of the body written to the file (see MyRequest#setDestinationUri), -1 when none was: the bytes written when it was cut
     */
    public long getReadBytes() {
        return mReadBytes;
    }

    /**
     * The download to the file was stopped, by its pace or its time (see #getCutReason): its size is 0 (see #getSizeForDownloadedFile)
     */
    public boolean isCut() {
        return mIsCut;
    }

    /**
     * What the download left in its file (cut, or broken off) is kept for the next try of its URL, which asks for the rest only (see
     * MyRequest#setResumable): the file isn't to be deleted
     */
    public boolean isPartKept() {
        return mIsPartKept;
    }

    /**
     * Of the file the part kept in this file is of (see #isPartKept), its size, when the part is of another URL than this one: a
     * download of this URL to the file would drop it. -1 with no part, or one of this URL's.
     */
    public static long getOthersPartBytes(File file, String url) {
        DownloadPart part = DownloadPart.load(file);

        return part != null && !part.url.equals(url) ? part.totalBytes : -1;
    }

    /**
     * The part kept in the file is let go of, with the file: it isn't of an update wanted any more
     */
    public static void dropPart(File file) {
        if (DownloadPart.noteOf(file).isFile()) {
            DownloadPart.delete(file);
            file.delete();
        }
    }

    /**
     * The file takes the place of the one a part is kept in (see #getOthersPartBytes): the part is let go of first
     *
     * @return whether it's there now
     */
    public static boolean replacePart(File whole, File file) {
        DownloadPart.delete(file);
        file.delete();

        return whole.renameTo(file);
    }

    /**
     * The longest a download to a file may take (see #isCut)
     */
    public static long getMaxDownloadTimeMs() {
        return MAX_DOWN_TIME_MS;
    }

    /**
     * Why the download was cut (see #isCut): what it's told with. Null when it wasn't.
     */
    @Nullable
    public String getCutReason() {
        return mCutReason;
    }

    /**
     * Why a download that has read so much in so long is cut (see #getCutReason), null when it goes on: it crawls (see SLOW_DOWN_CHECK_MS), or took
     * MAX_DOWN_TIME_MS. One that reads at a fair pace is left to end.
     */
    @Nullable
    static String describeCut(long elapsedMs, long readBytes) {
        if (elapsedMs > MAX_DOWN_TIME_MS) {
            return "not done after " + MAX_DOWN_TIME_MS / 60_000 + " min";
        }

        if (elapsedMs > SLOW_DOWN_CHECK_MS && readBytes * 1_000 / elapsedMs < MIN_BYTES_PER_SECOND) {
            return MIN_BYTES_PER_SECOND / 1024 + " KB/s or less after " + elapsedMs / 1_000 + " s";
        }

        return null;
    }

    /**
     * As #describeCut, for the download that went on over several connections (see #readRestInParallel): MAX_DOWN_TIME_MS is of the
     * whole download, and the pace is the connections' together over the time they've read, judged after SLOW_DOWN_CHECK_MS of
     * their own: they weren't cut at the one connection's minute.
     *
     * @param elapsedMs      since the download began
     * @param parallelMs     since the connections began
     * @param parallelBytes  written by the connections
     */
    @Nullable
    static String describeParallelCut(long elapsedMs, long parallelMs, long parallelBytes) {
        if (elapsedMs > MAX_DOWN_TIME_MS) {
            return "not done after " + MAX_DOWN_TIME_MS / 60_000 + " min";
        }

        return describeCut(parallelMs, parallelBytes);
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager connectivityManager
                = (ConnectivityManager) mContext.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo activeNetworkInfo = connectivityManager.getActiveNetworkInfo();
        return activeNetworkInfo != null && activeNetworkInfo.isConnected();
    }

    private static class ProgressResponseBody extends ResponseBody {

        private final ResponseBody responseBody;
        private final ProgressListener progressListener;
        private BufferedSource bufferedSource;

        ProgressResponseBody(ResponseBody responseBody, ProgressListener progressListener) {
            this.responseBody = responseBody;
            this.progressListener = progressListener;
        }

        @Override
        public MediaType contentType() {
            return responseBody.contentType();
        }

        @Override
        public long contentLength() {
            return responseBody.contentLength();
        }

        @Override
        public BufferedSource source() {
            if (bufferedSource == null) {
                bufferedSource = Okio.buffer(source(responseBody.source()));
            }
            return bufferedSource;
        }

        private Source source(Source source) {
            return new ForwardingSource(source) {
                long totalBytesRead = 0L;

                @Override
                public long read(Buffer sink, long byteCount) throws IOException {
                    long bytesRead = super.read(sink, byteCount);

                    if (progressListener == null) {
                        return bytesRead;
                    }

                    // read() returns the number of bytes read, or -1 if this source is exhausted.
                    totalBytesRead += bytesRead != -1 ? bytesRead : 0;
                    progressListener.update(totalBytesRead, responseBody.contentLength(), bytesRead == -1);
                    return bytesRead;
                }
            };
        }
    }

    public interface ProgressListener {
        void update(long bytesRead, long contentLength, boolean done);
    }

    /**
     * Asked before the body is read: throws to refuse it, e.g. no room for the file (see AppDownloader)
     */
    public interface SpaceCheck {
        /**
         * @param contentLength the size the server said, -1 when it didn't
         * @param heldBytes of it, what the file holds on the disk already, or gives back as the download writes over it from the
         *                  start: a part's bytes read, not its length, which counts the holes between them (see DownloadPart#getHeldBytes)
         */
        void check(long contentLength, long heldBytes);
    }

    public static class MyRequest {
        private final Uri mDownloadUri;
        private Uri mDestinationUri;
        private ProgressListener mProgressListener;
        private SpaceCheck mSpaceCheck;
        private boolean mIsResumable;

        public MyRequest(Uri uri) {
            mDownloadUri = uri;
        }

        public void setDestinationUri(Uri uri) {
            mDestinationUri = uri;
        }

        public void setProgressListener(ProgressListener listener) {
            mProgressListener = listener;
        }

        public void setSpaceCheck(SpaceCheck check) {
            mSpaceCheck = check;
        }

        /**
         * A download to the file (see #setDestinationUri) that is cut or breaks off leaves what it read there, and the next one of
         * the same URL asks for the rest only (see DownloadManager#isPartKept). The caller then leaves the file where it is.
         */
        public void setResumable(boolean resumable) {
            mIsResumable = resumable;
        }
    }
}
