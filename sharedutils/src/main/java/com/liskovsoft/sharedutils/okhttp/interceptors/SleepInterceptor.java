package com.liskovsoft.sharedutils.okhttp.interceptors;

import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.VisibleForTesting;

import java.io.IOException;

import okhttp3.ConnectionPool;
import okhttp3.Interceptor;
import okhttp3.Response;

/**
 * The first request after the device slept long makes connections of its own: the idle ones kept from before are closed. OkHttp counts how
 * long they were idle with System#nanoTime, which stands still while the device sleeps, so the evening's connections are fresh to it in
 * the morning, while the router and the servers dropped them. A request sent on one waits for the whole read timeout.
 * <p>
 * H5AW12PV #3, #4: a TV awake again after 14.4 h in the same process, its first requests timed out after 20 s each on connections made
 * before, and nothing loaded for about five minutes.
 */
public final class SleepInterceptor implements Interceptor {
    /**
     * After a sleep this long the idle connections are likely gone: a router forgets one in a few minutes
     */
    @VisibleForTesting
    static final long LONG_SLEEP_MS = 4 * 60_000;
    @VisibleForTesting
    static Clock sElapsed = SystemClock::elapsedRealtime;
    @VisibleForTesting
    static Clock sUptime = SystemClock::uptimeMillis;
    private static volatile long sLastSleepMs = -1;
    private static volatile long sLastSleepSeenMs = -1;
    private final ConnectionPool mPool;
    /**
     * Since the device's boot, as of the last request
     */
    private long mSleptMs = getSleptMs();

    @VisibleForTesting
    interface Clock {
        long now();
    }

    public SleepInterceptor(ConnectionPool pool) {
        mPool = pool;
    }

    @NonNull
    @Override
    public Response intercept(@NonNull Chain chain) throws IOException {
        dropAfterSleep();

        return chain.proceed(chain.request());
    }

    /**
     * The requests made at the same time wait for it: none takes a connection that's about to be closed
     */
    private synchronized void dropAfterSleep() {
        long sleptMs = getSleptMs();
        long sleepMs = sleptMs - mSleptMs;

        if (sleepMs < LONG_SLEEP_MS) {
            return; // the short ones add up
        }

        mSleptMs = sleptMs;
        sLastSleepMs = sleepMs;
        sLastSleepSeenMs = sElapsed.now();
        mPool.evictAll();
    }

    /**
     * @return how long the device slept before its connections were dropped last, -1 for never in this process
     */
    public static long getLastSleepMs() {
        return sLastSleepMs;
    }

    /**
     * @return how long ago that was seen, by the first request after it, -1 for never in this process
     */
    public static long getLastSleepSeenAgoMs() {
        return sLastSleepSeenMs >= 0 ? sElapsed.now() - sLastSleepSeenMs : -1;
    }

    private static long getSleptMs() {
        return sElapsed.now() - sUptime.now();
    }
}
