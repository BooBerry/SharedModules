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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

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
     * By name, when it was last warmed up (elapsed realtime). Guarded by itself.
     */
    private static final Map<String, Long> sWarmedUp = new HashMap<>();
    /**
     * The callbacks' thread, made at the first one. Guarded by sWarmedUp.
     */
    private static ExecutorService sExecutor;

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

        ExecutorService executor;

        synchronized (sWarmedUp) {
            if (!isDue(host, SystemClock.elapsedRealtime())) {
                return;
            }

            if (sExecutor == null) {
                sExecutor = Executors.newSingleThreadExecutor(new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable runnable) {
                        Thread thread = new Thread(runnable, "CronetHostWarmUp");
                        thread.setDaemon(true);
                        return thread;
                    }
                });
            }

            executor = sExecutor;
        }

        try {
            engine.newUrlRequestBuilder("https://" + host + PATH, new DropAnswer(), executor)
                    .setHttpMethod("HEAD")
                    .build()
                    .start();
        } catch (RuntimeException e) {
            Log.d(TAG, "Can't warm up " + host + ": " + e.getMessage());
        }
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
    }

    /**
     * The lookup and the connection are what it's for: its answer, whatever it is, is dropped
     */
    private static final class DropAnswer extends UrlRequest.Callback {
        @Override
        public void onRedirectReceived(UrlRequest request, UrlResponseInfo info, String newLocationUrl) {
            request.cancel();
        }

        @Override
        public void onResponseStarted(UrlRequest request, UrlResponseInfo info) {
            request.cancel();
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
        }
    }
}
