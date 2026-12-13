package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Random;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The rest of a download is read over 8 connections, then 4, 2 and 1 as they fail, from where each stage got to. The server is
 * made here: an interceptor that answers a range request from a byte array, with the faults each test needs.
 */
public class RangeDownloaderTest {
    private static final String URL = "https://updates.example.test/releases/app.apk";
    private static final String HOST = "updates.example.test";
    private static final int MIB = 1024 * 1024;
    private static final int TOTAL = 10 * MIB;
    /**
     * The start of the file, as the first connection wrote it
     */
    private static final int FROM = 2 * MIB;

    private byte[] mContent;
    private FakeServer mServer;
    private File mFile;
    private RangeDownloader mDownloader;

    @Before
    public void setUp() throws IOException {
        mContent = new byte[TOTAL];
        new Random(7).nextBytes(mContent);
        mServer = new FakeServer(mContent);
        mFile = File.createTempFile("rangedownloader", ".apk");
        Files.write(mFile.toPath(), Arrays.copyOf(mContent, FROM));
        mDownloader = downloader((written, connections) -> null);
    }

    @After
    public void tearDown() {
        mFile.delete();
    }

    private RangeDownloader downloader(RangeDownloader.Judge judge) {
        OkHttpClient client = new OkHttpClient.Builder().addInterceptor(mServer).build();
        RangeDownloader downloader = new RangeDownloader(client, URL, new HashMap<>(), mFile, TOTAL, judge);
        // The server here lets go of a connection at once
        downloader.setPauseBetweenStagesMs(0);
        return downloader;
    }

    private void assertFileIsTheContent() throws IOException {
        assertArrayEquals(mContent, Files.readAllBytes(mFile.toPath()));
    }

    @Test
    public void theRestIsReadOverEightConnectionsAtOnce() throws IOException {
        // Each of the first eight bodies waits for the others to be read: the test ends only when eight are open together
        mServer.barrier = new CyclicBarrier(8);

        assertTrue(mDownloader.start(FROM));
        assertNull(mDownloader.finish());

        assertFileIsTheContent();
        assertEquals(TOTAL - FROM, mDownloader.getWritten());
        assertTrue(mDownloader.getTrail().isEmpty());
        assertEquals(8, mServer.peakActive.get());
    }

    @Test
    public void aServerThatRefusesMoreThanTwoConnectionsIsReadByTwo() throws IOException {
        mServer.maxConnections = 2;
        mServer.readDelayMs = 100;

        assertTrue(mDownloader.start(FROM));
        assertNull(mDownloader.finish());

        assertFileIsTheContent();
        // 8 failed, 4 failed, 2 went through
        assertEquals(2, mDownloader.getTrail().size());
        assertTrue(mDownloader.getTrail().get(0), mDownloader.getTrail().get(0).startsWith("8 connections: "));
        assertTrue(mDownloader.getTrail().get(1), mDownloader.getTrail().get(1).startsWith("4 connections: "));
    }

    @Test
    public void aConnectionThatBreaksHalfWayIsTakenUpFromWhereItBroke() throws IOException {
        mServer.maxConnections = 2;
        mServer.breakMidBody = true;
        mServer.readDelayMs = 100;

        assertTrue(mDownloader.start(FROM));
        assertNull(mDownloader.finish());

        // Each byte at its own place: what a stage wrote is kept, and the next one begins after it
        assertFileIsTheContent();
        assertEquals(2, mDownloader.getTrail().size());
        assertEquals(TOTAL - FROM, mDownloader.getWritten());
    }

    @Test
    public void whenEvenOneConnectionFailsTheDownloadFailsWithTheServersHost() {
        // The first answer is the probe's: the connections after it are all refused
        mServer.failAfterRequests = 1;

        assertTrue(mDownloader.start(FROM));

        try {
            mDownloader.finish();
            fail("A download with no connection that works isn't done");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("Interrupted OkHttp request to https://" + HOST + "/"));
            assertTrue(e.getCause() instanceof IOException);
        }

        assertEquals(4, mDownloader.getTrail().size());
        assertTrue(mDownloader.getTrail().get(0).startsWith("8 connections: "));
        assertTrue(mDownloader.getTrail().get(1).startsWith("4 connections: "));
        assertTrue(mDownloader.getTrail().get(2).startsWith("2 connections: "));
        assertTrue(mDownloader.getTrail().get(3), mDownloader.getTrail().get(3).startsWith("1 connection: "));
    }

    @Test
    public void aServerThatSendsTheWholeFileForARangeLeavesTheDownloadAlone() throws IOException {
        mServer.ignoreRanges = true;

        assertFalse(mDownloader.start(FROM));

        assertEquals(1, mDownloader.getTrail().size());
        assertTrue(mDownloader.getTrail().get(0), mDownloader.getTrail().get(0).contains("HTTP 200"));
        assertTrue(mDownloader.getTrail().get(0), mDownloader.getTrail().get(0).contains("(" + HOST + ")"));
        // What the first connection wrote is as it was
        assertArrayEquals(Arrays.copyOf(mContent, FROM), Files.readAllBytes(mFile.toPath()));
        assertEquals(0, mServer.active.get());
    }

    @Test
    public void aServersErrorAnswerToTheFirstRangeNamesItsHost() {
        mServer.answerCode = 429;

        assertFalse(mDownloader.start(FROM));

        assertEquals("ranges: HTTP 429 (" + HOST + ")", mDownloader.getTrail().get(0));
        assertEquals(0, mServer.active.get());
    }

    @Test
    public void aRangeOfAnotherFileIsNotTakenForTheRest() {
        mServer.totalToSay = TOTAL + 1;

        assertFalse(mDownloader.start(FROM));

        assertEquals("ranges: Not the range asked for (" + HOST + ")", mDownloader.getTrail().get(0));
    }

    @Test
    public void theJudgeCutsTheDownloadAndTheConnectionsStop() throws IOException {
        // Slower than the judge's first look (a quarter of a second in)
        mServer.readDelayMs = 600;
        RangeDownloader cut = downloader((written, connections) -> "too slow on " + connections);

        assertTrue(cut.start(FROM));

        assertEquals("too slow on 8", cut.finish());
        assertTrue(cut.getWritten() < TOTAL - FROM);
        assertEquals(0, mServer.active.get());
    }

    @Test
    public void aShortRestIsLeftToTheConnectionThatReadTheStart() {
        assertFalse(RangeDownloader.worthSplitting(2 * RangeDownloader.MIN_SLICE_BYTES - 1));
        assertTrue(RangeDownloader.worthSplitting(2 * RangeDownloader.MIN_SLICE_BYTES));
    }

    /**
     * A server that answers a request for a range with the bytes of it
     */
    private static final class FakeServer implements Interceptor {
        private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d+)");
        private final byte[] mContent;
        /**
         * More connections at once than this are refused, or break half way (see breakMidBody)
         */
        volatile int maxConnections = Integer.MAX_VALUE;
        volatile boolean breakMidBody;
        volatile boolean ignoreRanges;
        volatile int failAfterRequests = Integer.MAX_VALUE;
        volatile int answerCode;
        volatile long totalToSay = TOTAL;
        /**
         * Each body waits this long before its first byte: the connections of a stage are open together
         */
        volatile long readDelayMs;
        /**
         * The first bodies to be read, as many as it has parties, wait for each other
         */
        volatile CyclicBarrier barrier;
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger peakActive = new AtomicInteger();
        private final AtomicInteger mRequests = new AtomicInteger();
        private final AtomicInteger mBarrierTaken = new AtomicInteger();

        FakeServer(byte[] content) {
            mContent = content;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request request = chain.request();

            if (mRequests.incrementAndGet() > failAfterRequests) {
                throw new IOException("refused");
            }

            if (answerCode != 0) {
                return answer(request, answerCode, "Error", null, ResponseBody.create(new byte[0], null));
            }

            int concurrent = active.incrementAndGet();
            peakActive.accumulateAndGet(concurrent, Math::max);

            if (concurrent > maxConnections && !breakMidBody) {
                active.decrementAndGet();
                throw new IOException("refused");
            }

            boolean breakHere = concurrent > maxConnections;
            Matcher range = RANGE.matcher(String.valueOf(request.header("Range")));

            if (ignoreRanges || !range.matches()) {
                return answer(request, 200, "OK", null, new FakeBody(mContent, false));
            }

            int start = Integer.parseInt(range.group(1));
            int end = Integer.parseInt(range.group(2));

            return answer(request, 206, "Partial Content", "bytes " + start + "-" + end + "/" + totalToSay,
                    new FakeBody(Arrays.copyOfRange(mContent, start, end + 1), breakHere));
        }

        private static Response answer(Request request, int code, String message, String contentRange, ResponseBody body) {
            Response.Builder builder = new Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .body(body);

            if (contentRange != null) {
                builder.header("Content-Range", contentRange);
            }

            return builder.build();
        }

        private final class FakeBody extends ResponseBody {
            private final byte[] mData;
            private final boolean mBreakHalfWay;
            private BufferedSource mSource;

            FakeBody(byte[] data, boolean breakHalfWay) {
                mData = data;
                mBreakHalfWay = breakHalfWay;
            }

            @Override
            public MediaType contentType() {
                return null;
            }

            @Override
            public long contentLength() {
                return mData.length;
            }

            @Override
            public synchronized BufferedSource source() {
                // The one source: the body's close closes the source its reader read from
                if (mSource != null) {
                    return mSource;
                }

                mSource = Okio.buffer(new Source() {
                    private int mPosition;
                    private boolean mStarted;
                    private boolean mClosed;

                    @Override
                    public long read(Buffer sink, long byteCount) throws IOException {
                        if (!mStarted) {
                            mStarted = true;
                            waitForTheOthers();
                        }

                        if (mBreakHalfWay && mPosition >= mData.length / 2) {
                            throw new IOException("connection broken");
                        }

                        if (mPosition >= mData.length) {
                            return -1;
                        }

                        int length = (int) Math.min(Math.min(byteCount, 8192), mData.length - mPosition);
                        sink.write(mData, mPosition, length);
                        mPosition += length;

                        return length;
                    }

                    @Override
                    public Timeout timeout() {
                        return Timeout.NONE;
                    }

                    @Override
                    public void close() {
                        if (!mClosed) {
                            mClosed = true;
                            active.decrementAndGet();
                        }
                    }
                });

                return mSource;
            }

            private void waitForTheOthers() throws IOException {
                try {
                    CyclicBarrier gate = barrier;

                    if (gate != null && mBarrierTaken.getAndIncrement() < gate.getParties()) {
                        gate.await(10, TimeUnit.SECONDS);
                    }

                    if (readDelayMs > 0) {
                        Thread.sleep(readDelayMs);
                    }
                } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
                    throw new IOException("the others never came", e);
                }
            }
        }
    }
}
