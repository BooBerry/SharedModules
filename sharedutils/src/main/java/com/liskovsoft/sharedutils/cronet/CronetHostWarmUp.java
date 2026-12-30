package com.liskovsoft.sharedutils.cronet;

import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.liskovsoft.sharedutils.mylogger.Log;

import org.chromium.net.CronetEngine;
import org.chromium.net.CronetException;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * A server's name is looked up, and a connection to it made, on Cronet's engine ahead of the requests that go to it: a request for
 * nothing (see PATH), dropped at its answer. Cronet looks names up itself and keeps its own host cache, so a lookup made elsewhere
 * (e.g. through OkHttp's resolver, as the stream's server is when a video's formats come) leaves its first request to look the name
 * up again: of the 33 lookups of 0.5 s or more in 1,339 starts (69 submissions to 2026-12-11), 23 were Cronet's, 16 of them of a
 * name looked up seconds to hours before ("DNS 932 ms, host seen 0 s ago", 7QTBFA8C). The connection made stays in the engine's
 * pool for the request that follows (a median 133 ms of connect and TLS after the lookup, 474 ms at the 90th percentile).
 * <p>
 * Only on an engine made already (see CronetManager#peekEngine): one isn't made for this, the player that doesn't use Cronet has
 * none.
 */
public final class CronetHostWarmUp {
    private static final String TAG = CronetHostWarmUp.class.getSimpleName();
    /**
     * Answered with 204 and no body by Google's media and web servers
     */
    private static final String PATH = "/generate_204";
    /**
     * A name warmed up isn't again this soon: its lookup is cached and its connection kept (e.g. a video's formats fetched ahead, then
     * taken at its start)
     */
    @VisibleForTesting
    static final long AGAIN_MS = 30_000;
    private static final int MAX_HOSTS = 32;
    /**
     * As many connections as a start has requests at once, its two tracks' inits, where each request takes one (see
     * #isConnectionPerRequest). FCCTD58Z yQBpyqmTBe4: the audio's init took the one warmed up, the video's made its own, 639 ms.
     */
    @VisibleForTesting
    static final int START_REQUESTS = 2;
    /**
     * A spare connection is asked for this long after the request it's made beside: that one takes an idle one, if there is
     */
    private static final long SPARE_DELAY_MS = 50;
    /**
     * By name, when it was last warmed up (elapsed realtime). Guarded by itself.
     */
    private static final Map<String, Long> sWarmedUp = new HashMap<>();
    /**
     * The callbacks' thread, made at the first one. Guarded by sWarmedUp.
     */
    private static ScheduledExecutorService sExecutor;
    /**
     * Of the last answer
     */
    private static volatile boolean sIsConnectionPerRequest;

    public interface Listener {
        /**
         * On a thread of its own
         *
         * @param httpCode of the answer, -1 for none
         * @param error why there's no answer, null for one
         */
        void onEnded(int httpCode, @Nullable Exception error);
    }

    private CronetHostWarmUp() {
    }

    /**
     * Never throws: what fails here is the request's own to meet.
     *
     * @param host e.g. rr3---sn-4g5e6nzl.googlevideo.com, null for none
     */
    public static void warmUp(@Nullable String host) {
        CronetEngine engine = CronetManager.peekEngine();

        if (engine == null || host == null || host.isEmpty()) {
            return;
        }

        synchronized (sWarmedUp) {
            if (!isDue(host, SystemClock.elapsedRealtime())) {
                return;
            }
        }

        for (int i = 0; i < (sIsConnectionPerRequest ? START_REQUESTS : 1); i++) {
            connect(engine, host, null);
        }
    }

    /**
     * The last answer came on a connection that takes one request at a time (HTTP/1.1 over TCP), as where the network, or a VPN, lets no
     * HTTP/3 through. One whose answer isn't read to its end is dropped with it, and the next request makes a new one.
     */
    public static boolean isConnectionPerRequest() {
        return sIsConnectionPerRequest && CronetManager.peekEngine() != null;
    }

    /**
     * Another connection to the host than the one the request made just now takes, for the request after it (see #isConnectionPerRequest).
     * Never throws.
     */
    public static void openSpare(String host, Listener listener) {
        getExecutor().schedule(() -> {
            CronetEngine engine = CronetManager.peekEngine();

            if (engine != null) {
                connect(engine, host, listener);
            }
        }, SPARE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * After the player's own requests: a connection that's made while one of them waits is the player's
     */
    private static void connect(CronetEngine engine, String host, @Nullable Listener listener) {
        try {
            engine.newUrlRequestBuilder("https://" + host + PATH, new DropAnswer(listener), getExecutor())
                    .setHttpMethod("HEAD")
                    .setPriority(UrlRequest.Builder.REQUEST_PRIORITY_LOWEST)
                    .build()
                    .start();
        } catch (RuntimeException e) {
            Log.d(TAG, "Can't warm up " + host + ": " + e.getMessage());

            if (listener != null) {
                listener.onEnded(-1, e);
            }
        }
    }

    private static ScheduledExecutorService getExecutor() {
        synchronized (sWarmedUp) {
            if (sExecutor == null) {
                sExecutor = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "CronetHostWarmUp");
                        thread.setDaemon(true);
                        return thread;
                    }
                });
            }

            return sExecutor;
        }
    }

    /**
     * @param protocol as Cronet names it, e.g. "h3", "h2", "http/1.1", and "unknown" for an HTTP/1.1 the TLS handshake didn't name
     */
    @VisibleForTesting
    static boolean isConnectionPerRequest(@Nullable String protocol) {
        return protocol != null && (protocol.equals("unknown") || protocol.startsWith("http/1"));
    }

    /**
     * The name wasn't warmed up within AGAIN_MS: noted as warmed up now. Under sWarmedUp's lock.
     */
    @VisibleForTesting
    static boolean isDue(String host, long nowMs) {
        Long lastMs = sWarmedUp.get(host);

        if (lastMs != null && nowMs - lastMs < AGAIN_MS) {
            return false;
        }

        // A few names a video: the oldest ones were of videos long gone
        if (sWarmedUp.size() >= MAX_HOSTS) {
            sWarmedUp.clear();
        }

        sWarmedUp.put(host, nowMs);

        return true;
    }

    @VisibleForTesting
    static void resetForTesting() {
        synchronized (sWarmedUp) {
            sWarmedUp.clear();
        }

        sIsConnectionPerRequest = false;
    }

    /**
     * The lookup and the connection are what it's for: its answer, whatever it is, is dropped
     */
    private static final class DropAnswer extends UrlRequest.Callback {
        @Nullable
        private final Listener mListener;

        DropAnswer(@Nullable Listener listener) {
            mListener = listener;
        }

        @Override
        public void onRedirectReceived(UrlRequest request, UrlResponseInfo info, String newLocationUrl) {
            onAnswer(info);
            request.cancel();
        }

        @Override
        public void onResponseStarted(UrlRequest request, UrlResponseInfo info) {
            onAnswer(info);
            request.cancel();
        }

        private void onAnswer(UrlResponseInfo info) {
            sIsConnectionPerRequest = isConnectionPerRequest(info.getNegotiatedProtocol());

            if (mListener != null) {
                mListener.onEnded(info.getHttpStatusCode(), null);
            }
        }

        @Override
        public void onReadCompleted(UrlRequest request, UrlResponseInfo info, ByteBuffer byteBuffer) {
            request.cancel();
        }

        @Override
        public void onSucceeded(UrlRequest request, UrlResponseInfo info) {
            // Nothing to do with it
        }

        @Override
        public void onFailed(UrlRequest request, UrlResponseInfo info, CronetException error) {
            // The player's request meets the same, and tells it
            if (mListener != null) {
                mListener.onEnded(-1, error);
            }
        }
    }
}
