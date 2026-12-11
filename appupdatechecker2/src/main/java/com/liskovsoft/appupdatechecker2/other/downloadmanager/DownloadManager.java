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
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.OkHttpClient.Builder;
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
import java.util.HashMap;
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
     * Why the download was cut (see #isCut), e.g. "25 KB/s or less after 60 s", null when it wasn't
     */
    @Nullable
    private String mCutReason;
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

        Response response = OkHttpManager.instance().doRequest(url, mClient, mHeaders);

        if (response == null || response.body() == null) {
            throw new IllegalStateException("Error: bad response");
        }

        // What answered: a failed download's report tells a 404 or a captive portal's page from the network failing
        mResponseCode = response.code();
        MediaType contentType = response.body().contentType();
        mContentType = contentType != null ? contentType.toString() : response.header("Content-Type");

        mResponseStream = new BufferedInputStream(response.body().byteStream());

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

    private Uri streamToFile(InputStream is, Uri destination) {
        if (destination == null) {
            return null;
        }

        FileOutputStream fos = null;

        try {
            long downStartTimeMs = System.currentTimeMillis();

            fos = new FileOutputStream(destination.getPath());

            byte[] buffer = new byte[1024];
            int len1;
            int totalLen = 0;
            while ((len1 = is.read(buffer)) != -1) {
                totalLen += len1;
                fos.write(buffer, 0, len1);

                String cutReason = describeCut(System.currentTimeMillis() - downStartTimeMs, totalLen);

                if (cutReason != null) {
                    // Oops. Downloading is taken too much time. Cancelling...
                    mReadBytes = totalLen;
                    mIsCut = true;
                    mCutReason = cutReason;
                    totalLen = 0;
                    break;
                }
            }

            if (!mIsCut) {
                mReadBytes = totalLen;
            }

            mTotalLen = totalLen;
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        } finally {
            FileHelpers.closeStream(fos);
            FileHelpers.closeStream(is);
        }

        return destination;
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
     * Of the body written to the file (see MyRequest#setDestinationUri), -1 when none was: the bytes written when it was cut
     */
    public long getReadBytes() {
        return mReadBytes;
    }

    /**
     * The download to the file took over a minute and was stopped: its size is 0 (see #getSizeForDownloadedFile)
     */
    public boolean isCut() {
        return mIsCut;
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

    public static class MyRequest {
        private final Uri mDownloadUri;
        private Uri mDestinationUri;
        private ProgressListener mProgressListener;

        public MyRequest(Uri uri) {
            mDownloadUri = uri;
        }

        public void setDestinationUri(Uri uri) {
            mDestinationUri = uri;
        }

        public void setProgressListener(ProgressListener listener) {
            mProgressListener = listener;
        }
    }
}
