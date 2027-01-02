package com.liskovsoft.sharedutils.okhttp;

import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Connection;

/**
 * What connections one request went on, for a request that's slow to tell: a new one and after how many connects, or one of the pool
 * and how long it had been idle. HTTP/1.1 has no ping that finds an idle connection the server or a router dropped: a request on one
 * waits for its timeout. NN79NGR2 #1: a /player request got no answer for 20 s, and nothing told which it was on; N71QMDHZ,
 * HGQ3663D: BotGuard's script took 10 s, and nothing told how many connections it took.<br/>
 * Of the calls made on the threads it's entered on (see #enter), of the app's client (see FailedConnections, its listener).
 */
public final class CallConnection {
    private static final ThreadLocal<CallConnection> sCurrent = new ThreadLocal<>();
    /**
     * Of the connections in a pool: when their last call let them go (elapsed realtime). Gone with the connection.
     */
    private static final Map<Connection, Long> sIdleSinceMs = Collections.synchronizedMap(new WeakHashMap<>());
    private final AtomicInteger mCalls = new AtomicInteger();
    private final AtomicInteger mConnects = new AtomicInteger();
    /**
     * Of the last connection a call got: null for none yet
     */
    @Nullable
    private volatile String mConnection;

    @Nullable
    public static CallConnection current() {
        return sCurrent.get();
    }

    /**
     * The calls made on this thread are told to it, until {@link #exit}
     *
     * @return the one it replaces, to give back to {@link #exit}
     */
    @Nullable
    public CallConnection enter() {
        CallConnection previous = sCurrent.get();
        sCurrent.set(this);

        return previous;
    }

    public void exit(@Nullable CallConnection previous) {
        if (previous != null) {
            sCurrent.set(previous);
        } else {
            sCurrent.remove();
        }
    }

    void onCall() {
        mCalls.incrementAndGet();
    }

    void onConnect() {
        mConnects.incrementAndGet();
    }

    void onAcquired(@NonNull Connection connection, boolean isNew) {
        Long idleSinceMs = isNew ? null : sIdleSinceMs.get(connection);

        mConnection = isNew ? "new connection" : idleSinceMs == null ? "reused connection"
                : "connection idle " + (SystemClock.elapsedRealtime() - idleSinceMs) / 1_000 + " s";
    }

    static void onReleased(@NonNull Connection connection) {
        sIdleSinceMs.put(connection, SystemClock.elapsedRealtime());
    }

    /**
     * So far, e.g. "connection idle 79 s", "new connection, 3 connects, 2 requests", "no connection, 2 connects". Any thread.
     */
    @NonNull
    public String describe() {
        String connection = mConnection;
        int connects = mConnects.get();
        int calls = mCalls.get();
        StringBuilder result = new StringBuilder(connection != null ? connection : "no connection");

        // One is the new connection's own
        if (connects > 1 || connects == 1 && connection == null) {
            result.append(", ").append(connects).append(connects == 1 ? " connect" : " connects");
        }

        if (calls > 1) {
            result.append(", ").append(calls).append(" requests");
        }

        return result.toString();
    }
}
