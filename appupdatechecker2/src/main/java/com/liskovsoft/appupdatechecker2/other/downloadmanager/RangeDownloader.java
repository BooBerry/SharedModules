package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import androidx.annotation.Nullable;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rest of a file read over several connections at once, each reading its own byte range of the one URL (an HTTP Range request),
 * after the first connection read the start of it alone (see DownloadManager#streamToFile). Where the pace is held down per
 * connection (by the server, or by the network for each of them), the connections' paces add up. electriceel 0X2AC3EJ #22-#45
 * (India): 26 tries of a 42 MB apk on one connection, each cut at a minute with 2-40 MB read at 34-602 KB/s, 456 MB read in all and
 * thrown away.
 * <p>
 * The connections are used in stages. The first stage reads with CONNECTIONS[0] of them. When a connection fails (it can't connect,
 * breaks or stalls, or the server answers a range with anything but its bytes, e.g. a 429 for too many connections) the stage ends,
 * and the next one reads what is left over the next of CONNECTIONS: 8, then 4, then 2, then 1. What a stage wrote is kept, so a
 * stage begins where the one before got to. A failure of the last stage is the download's failure.
 * <p>
 * The file is written at each range's own place (see FileChannel#write): the part before the first range was written by the caller
 * and is left as it is.
 */
final class RangeDownloader {
    /**
     * How many connections each stage reads with: the next one is used after a stage's failure
     */
    static final int[] CONNECTIONS = {8, 4, 2, 1};
    /**
     * No range is smaller than this (but the last of a stretch), so a short rest isn't cut into requests that are mostly overhead
     */
    static final long MIN_SLICE_BYTES = 1024 * 1024;
    /**
     * A stage cuts what's left into this many ranges for each of its connections, so that a connection that finishes early takes
     * another range instead of waiting for the slowest one
     */
    private static final int SLICES_PER_CONNECTION = 2;
    private static final int BUFFER_BYTES = 16 * 1024;
    /**
     * How long a stage waits after the one before it failed: the server still counts the connections that were cut as open for a
     * moment, so the next stage's would be refused as too many again, and so would the one after it (a 429 for more than three at
     * once, tried on a local server: 8, 4, 2 and 1 connections all refused when each began at once)
     */
    private static final long PAUSE_BETWEEN_STAGES_MS = 1_000;
    /**
     * How often the judge is asked while a stage reads
     */
    private static final long POLL_MS = 250;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+|\\*)");

    /**
     * Whether the download is to be cut, asked every POLL_MS while a stage reads
     */
    interface Judge {
        /**
         * @param writtenBytes written by this class so far, not counting what the caller wrote before it
         * @param connections  of the stage reading now
         * @return why the download is cut, null to go on
         */
        @Nullable
        String cutReason(long writtenBytes, int connections);
    }

    /**
     * One range of the file, read by one connection at a time
     */
    private static final class Slice {
        final long end;
        /**
         * The next byte to read: the range is done when it reaches end
         */
        volatile long pos;
        /**
         * Of the first range of the first stage, the answer it was asked with (see #start): read by the connection that takes the range
         */
        @Nullable
        Response opened;

        Slice(long start, long end) {
            this.pos = start;
            this.end = end;
        }

        @Nullable
        Response takeOpened() {
            Response response = opened;
            opened = null;
            return response;
        }
    }

    /**
     * Where a request is, as its tag: at its URL, then where each redirect leads. The error of one that can't connect doesn't say (see
     * #open).
     */
    private static final class Hop {
        /**
         * Null before its first request
         */
        @Nullable
        volatile HttpUrl url;
    }

    private final OkHttpClient mClient;
    private final String mUrl;
    private final Map<String, String> mHeaders;
    private final File mFile;
    private final long mTotalBytes;
    private final Judge mJudge;
    /**
     * Each stage that failed, and the probe that did: "4 connections: HTTP 429 (host)"
     */
    private final List<String> mTrail = new ArrayList<>();
    private final AtomicLong mWritten = new AtomicLong();
    private List<Slice> mSlices;
    private FileChannel mChannel;
    private volatile boolean mAbort;
    private AtomicReference<Exception> mStageError = new AtomicReference<>();
    /**
     * Every request made, of all stages: the first range's is made before the first stage, and cancelling a finished one does nothing
     */
    private final List<Call> mCalls = new CopyOnWriteArrayList<>();
    private ConcurrentLinkedQueue<Slice> mQueue = new ConcurrentLinkedQueue<>();
    @Nullable
    private String mCutReason;
    /**
     * See #getHost
     */
    @Nullable
    private volatile String mHost;
    private long mPauseBetweenStagesMs = PAUSE_BETWEEN_STAGES_MS;

    /**
     * @param client     one that speaks HTTP/1.1 only: a connection per request, where HTTP/2 would carry them all on one
     * @param headers    of each request, e.g. the user agent
     * @param file       the one the caller wrote the start of: the rest is written into it
     * @param totalBytes of the whole file, as the server's first answer said
     */
    RangeDownloader(OkHttpClient client, String url, Map<String, String> headers, File file, long totalBytes, Judge judge) {
        mClient = client.newBuilder().addNetworkInterceptor(RangeDownloader::followHop).build();
        mUrl = url;
        mHeaders = headers;
        mFile = file;
        mTotalBytes = totalBytes;
        mJudge = judge;
    }

    /**
     * Whether a rest of this many bytes is worth reading over several connections: a shorter one is left to the connection that read
     * the start
     */
    static boolean worthSplitting(long restBytes) {
        return restBytes >= 2 * MIN_SLICE_BYTES;
    }

    /**
     * Asks for the first range, to know that the server answers ranges with their bytes before the caller lets go of the connection it
     * has: one that doesn't (it sends the whole file again, or fails) leaves the download as it was.
     *
     * @param from where the rest begins: the bytes the caller wrote
     * @return whether the server did. If it didn't, nothing was changed and the reason is in #getTrail.
     */
    boolean start(long from) {
        List<long[]> rest = new ArrayList<>();
        rest.add(new long[]{from, mTotalBytes});

        return start(rest);
    }

    /**
     * As {@link #start(long)}, for a rest in several stretches: what a download that was cut left unread (see #getUnfinished), taken
     * up by a later try (see DownloadPart)
     *
     * @param rest each a start and an end (exclusive), in the file's order
     */
    boolean start(List<long[]> rest) {
        mSlices = split(rest, CONNECTIONS[0]);
        Slice first = mSlices.get(0);

        try {
            first.opened = open(first.pos, first.end - 1, new Hop());
            mHost = first.opened.request().url().host();
            return true;
        } catch (IOException | RuntimeException e) {
            mTrail.add("ranges: " + e.getMessage());
            mSlices = null;
            return false;
        }
    }

    /**
     * Reads the rest, after #start answered true
     *
     * @return null when the whole file is written, else why the judge cut it
     * @throws IllegalStateException when the last stage failed too (the file is left as far as it got)
     */
    @Nullable
    String finish() {
        try (RandomAccessFile file = new RandomAccessFile(mFile, "rw")) {
            mChannel = file.getChannel();
            Exception last = null;

            for (int i = 0; i < CONNECTIONS.length; i++) {
                int connections = CONNECTIONS[i];

                if (i > 0) {
                    pause();
                    mSlices = split(unfinished(), connections);
                }

                runStage(connections);

                // Before the judge's cut: its look can come as the last connection ends, and a file that's whole isn't cut
                if (unfinished().isEmpty()) {
                    if (mChannel.size() != mTotalBytes) {
                        throw new IllegalStateException("Written " + mChannel.size() + " bytes of " + mTotalBytes);
                    }

                    return null;
                }

                if (mCutReason != null) {
                    return mCutReason;
                }

                last = mStageError.get() != null ? mStageError.get() : new IllegalStateException("A connection ended before its range");
                mTrail.add(connections + (connections == 1 ? " connection: " : " connections: ") + last.getMessage());
            }

            // Its message as it is: it names the server (see #check, #wrap)
            throw last instanceof RuntimeException ? (RuntimeException) last : new IllegalStateException(last.getMessage(), last);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * For tests: the wait between a failed stage and the next
     */
    void setPauseBetweenStagesMs(long pauseMs) {
        mPauseBetweenStagesMs = pauseMs;
    }

    private void pause() {
        if (mPauseBetweenStagesMs <= 0) {
            return;
        }

        try {
            Thread.sleep(mPauseBetweenStagesMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    /**
     * Of what finish wrote
     */
    long getWritten() {
        return mWritten.get();
    }

    /**
     * What isn't read yet (start, end exclusive, in the file's order), once finish answered a cut or failed: what a later try goes on
     * from (see DownloadPart). Empty when nothing was begun.
     */
    List<long[]> getUnfinished() {
        return mSlices != null ? unfinished() : new ArrayList<>();
    }

    /**
     * Of the server the last request noted was at: the one that answered the first range (see #start), then the one each stage failed
     * with. It isn't always the URL's: GitHub redirects a release file to another server, and each range asks both. Null before the
     * first range's answer.
     */
    @Nullable
    String getHost() {
        return mHost;
    }

    /**
     * Each stage that failed with why, in order, and the probe if it failed (see #start): for the log
     */
    List<String> getTrail() {
        return mTrail;
    }

    private void runStage(int connections) {
        mAbort = false;
        mStageError = new AtomicReference<>();
        mQueue = new ConcurrentLinkedQueue<>(mSlices);

        int workers = Math.min(connections, mSlices.size());
        ExecutorService pool = Executors.newFixedThreadPool(workers, runnable -> {
            Thread thread = new Thread(runnable, "UpdateDownload");
            thread.setDaemon(true);
            return thread;
        });

        for (int i = 0; i < workers; i++) {
            pool.execute(this::work);
        }

        pool.shutdown();

        try {
            while (!pool.awaitTermination(POLL_MS, TimeUnit.MILLISECONDS)) {
                if (mCutReason == null) {
                    mCutReason = mJudge.cutReason(mWritten.get(), connections);

                    if (mCutReason != null) {
                        abort();
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            mStageError.compareAndSet(null, new IllegalStateException("Interrupted"));
            abort();
            pool.shutdownNow();
        }

        // The first range's answer, if no connection took it
        for (Slice slice : mSlices) {
            Response response = slice.takeOpened();

            if (response != null) {
                response.close();
            }
        }
    }

    private void work() {
        Slice slice;

        while (!mAbort && (slice = mQueue.poll()) != null) {
            Hop hop = new Hop();

            try {
                read(slice, hop);
            } catch (Exception e) {
                fail(e, hop.url);
                return;
            }
        }
    }

    private void fail(Exception error, @Nullable HttpUrl url) {
        // The first one is the stage's: the others are the cancelled connections', or the stage's end of it
        if (mStageError.compareAndSet(null, error)) {
            if (url != null) {
                mHost = url.host();
            }

            abort();
        }
    }

    private void abort() {
        mAbort = true;

        for (Call call : mCalls) {
            call.cancel();
        }
    }

    private void read(Slice slice, Hop hop) throws IOException {
        Response opened = slice.takeOpened();

        try (Response response = opened != null ? opened : open(slice.pos, slice.end - 1, hop)) {
            HttpUrl url = response.request().url();
            hop.url = url;
            InputStream in = response.body().byteStream();
            byte[] buffer = new byte[BUFFER_BYTES];

            while (slice.pos < slice.end && !mAbort) {
                int read;

                try {
                    read = in.read(buffer, 0, (int) Math.min(buffer.length, slice.end - slice.pos));
                } catch (IOException e) {
                    throw wrap(e, url);
                }

                if (read == -1) {
                    break;
                }

                write(buffer, read, slice.pos);
                slice.pos += read;
                mWritten.addAndGet(read);
            }

            if (slice.pos < slice.end && !mAbort) {
                throw wrap(new EOFException("Ended " + (slice.end - slice.pos) + " bytes short"), url);
            }
        }
    }

    private void write(byte[] buffer, int length, long position) throws IOException {
        ByteBuffer bytes = ByteBuffer.wrap(buffer, 0, length);

        while (bytes.hasRemaining()) {
            position += mChannel.write(bytes, position);
        }
    }

    /**
     * Asks for the bytes of a range: the answer is one to read, with its status and what range it says it has checked
     *
     * @param hop where the request is, also once it failed
     */
    private Response open(long start, long endInclusive, Hop hop) throws IOException {
        Request.Builder builder = new Request.Builder().url(mUrl);

        for (Map.Entry<String, String> header : mHeaders.entrySet()) {
            builder.header(header.getKey(), header.getValue());
        }

        // The range is of the file's own bytes, not of a compressed copy of them
        Request request = builder
                .header("Range", "bytes=" + start + "-" + endInclusive)
                .header("Accept-Encoding", "identity")
                .tag(Hop.class, hop)
                .build();
        hop.url = request.url();
        Call call = mClient.newCall(request);
        mCalls.add(call);

        if (mAbort) {
            call.cancel();
        }

        Response response;

        try {
            response = call.execute();
        } catch (IOException e) {
            throw wrap(e, hop.url);
        }

        try {
            check(response, start, endInclusive);
        } catch (IOException | RuntimeException e) {
            response.close();
            throw e;
        }

        return response;
    }

    /**
     * The network interceptor of the requests: once a redirect is answered, the request is where it leads (see Hop)
     */
    private static Response followHop(Interceptor.Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        Hop hop = chain.request().tag(Hop.class);
        HttpUrl next = DownloadManager.getRedirect(response);

        if (hop != null && next != null) {
            hop.url = next;
        }

        return response;
    }

    /**
     * Whether the server answered the range with its bytes: 206 and a Content-Range of this range of the same file. The host it names
     * is the server that answered.
     */
    private void check(Response response, long start, long endInclusive) throws IOException {
        String host = response.request().url().host();

        if (response.code() == 200) {
            // It sent the whole file: it doesn't do ranges
            throw new IOException("HTTP 200, no ranges (" + host + ")");
        }

        if (response.code() != 206) {
            throw new IOException("HTTP " + response.code() + " (" + host + ")");
        }

        String contentRange = response.header("Content-Range");
        Matcher matcher = contentRange != null ? CONTENT_RANGE.matcher(contentRange) : null;

        if (matcher == null || !matcher.matches() || Long.parseLong(matcher.group(1)) != start
                || Long.parseLong(matcher.group(2)) > endInclusive
                || (!"*".equals(matcher.group(3)) && Long.parseLong(matcher.group(3)) != mTotalBytes)) {
            throw new IOException("Not the range asked for (" + host + ")");
        }
    }

    /**
     * An error of a request, named as the other requests of the app are (see OkHttpManager#doRequest): the URL without its query, so
     * what the user is told, and a report, has the server's host
     */
    private static IllegalStateException wrap(IOException error, HttpUrl url) {
        return new IllegalStateException("Interrupted OkHttp request to " + url.newBuilder().query(null).fragment(null).build(), error);
    }

    /**
     * What's left of the ranges: each that isn't done, from where it got to
     */
    private List<long[]> unfinished() {
        List<long[]> rest = new ArrayList<>();

        for (Slice slice : mSlices) {
            if (slice.pos < slice.end) {
                rest.add(new long[]{slice.pos, slice.end});
            }
        }

        return rest;
    }

    /**
     * Cuts stretches of the file (start, end exclusive) into the ranges of a stage
     */
    private static List<Slice> split(List<long[]> stretches, int connections) {
        long rest = 0;

        for (long[] stretch : stretches) {
            rest += stretch[1] - stretch[0];
        }

        long size = Math.max(MIN_SLICE_BYTES, (rest + connections * SLICES_PER_CONNECTION - 1) / (connections * SLICES_PER_CONNECTION));
        List<Slice> slices = new ArrayList<>();

        for (long[] stretch : stretches) {
            for (long start = stretch[0]; start < stretch[1]; ) {
                long end = Math.min(stretch[1], start + size);

                // A tail of half a range or less goes with the range before it
                if (stretch[1] - end < size / 2) {
                    end = stretch[1];
                }

                slices.add(new Slice(start, end));
                start = end;
            }
        }

        return slices;
    }
}
