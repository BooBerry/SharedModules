package com.liskovsoft.sharedutils.okhttp;

import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.util.LinkedHashMap;
import java.util.Map;

import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;

/**
 * What connection the last failed request to a host was made on: a timeout on a reused one may be of a connection the server had dropped
 * (see SleepInterceptor), one on a new connection isn't. H5AW12PV #3, #4 didn't say which. Of the app's client, not the player's media
 * (its connections have a listener of their own).
 */
public final class FailedConnections extends EventListener {
    public static final String NEW = "new";
    public static final String REUSED = "reused";
    /**
     * It failed before it had one: in its lookup, or as it connected
     */
    public static final String NONE = "none";
    static final Factory FACTORY = call -> new FailedConnections();
    @VisibleForTesting
    static final int MAX_HOSTS = 16;
    /**
     * An older failure isn't of the error that's told now
     */
    private static final long RECENT_MS = 60_000;
    /**
     * By host, the last to fail last
     */
    private static final Map<String, Failed> sFailed = new LinkedHashMap<>();
    // Several addresses may be tried at once, each on a thread of its own
    private volatile boolean mIsConnecting;
    private volatile String mConnection = NONE;
    /**
     * Of the request the call is made for, when it wants to know (see CallConnection): the listener is made with the call, on the
     * thread that makes it, and its connects may run on others
     */
    @Nullable
    private final CallConnection mCallConnection = CallConnection.current();

    private static final class Failed {
        final String connection;
        final long timeMs = SystemClock.elapsedRealtime();

        Failed(String connection) {
            this.connection = connection;
        }
    }

    private FailedConnections() {
        if (mCallConnection != null) {
            mCallConnection.onCall();
        }
    }

    @Override
    public void dnsStart(@NonNull Call call, @NonNull String domainName) {
        mConnection = NONE;
    }

    @Override
    public void connectStart(@NonNull Call call, @NonNull InetSocketAddress inetSocketAddress, @NonNull Proxy proxy) {
        mIsConnecting = true;
        mConnection = NONE;

        if (mCallConnection != null) {
            mCallConnection.onConnect();
        }
    }

    @Override
    public void connectionAcquired(@NonNull Call call, @NonNull Connection connection) {
        if (mCallConnection != null) {
            mCallConnection.onAcquired(connection, mIsConnecting);
        }

        mConnection = mIsConnecting ? NEW : REUSED;
        mIsConnecting = false;
    }

    @Override
    public void connectionReleased(@NonNull Call call, @NonNull Connection connection) {
        CallConnection.onReleased(connection);
    }

    @Override
    public void callFailed(@NonNull Call call, @NonNull IOException ioe) {
        String host = call.request().url().host();

        synchronized (sFailed) {
            sFailed.remove(host);

            if (sFailed.size() >= MAX_HOSTS) {
                sFailed.remove(sFailed.keySet().iterator().next());
            }

            sFailed.put(host, new Failed(mConnection));
        }
    }

    /**
     * @return NEW, REUSED or NONE, null when no request to the host failed lately
     */
    @Nullable
    public static String get(@Nullable String host) {
        synchronized (sFailed) {
            Failed failed = host != null ? sFailed.get(host) : null;

            return failed != null && SystemClock.elapsedRealtime() - failed.timeMs <= RECENT_MS ? failed.connection : null;
        }
    }
}
