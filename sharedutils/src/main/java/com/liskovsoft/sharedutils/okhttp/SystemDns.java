package com.liskovsoft.sharedutils.okhttp;

import android.content.Context;
import android.net.ConnectivityManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import com.liskovsoft.sharedutils.prefs.GlobalPreferences;

import okhttp3.Dns;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The system's DNS (see okhttp3.Dns#SYSTEM), its lookups of one name at a time joined and their answer kept for a short while, as the
 * public servers' are (see PublicDnsResolver). Each new connection asked the system again, which doesn't always have the answer at hand:
 * 3Y7RK039, a VPN whose lookups took 0.65-0.71 s each, of a server looked up a second before.<br/>
 * A lookup with no answer after ASK_AGAIN_MS is asked again beside the first, and the first of them that ends is the answer: one of
 * 3Y7RK039's never ended, where the others of its name took 0.7 s, and the lookups that join one would wait for it as long.<br/>
 * An answer is kept for the network it came on only.
 */
final class SystemDns implements Dns {
    /**
     * A fifth of the shortest TTL of the names the app asks for (300 s, www.youtube.com's; a media server's is 1800 s): the system
     * doesn't tell it
     */
    @VisibleForTesting
    static final long KEEP_MS = 60_000;
    /**
     * Three times the slowest usual lookup seen (3Y7RK039)
     */
    @VisibleForTesting
    static final long ASK_AGAIN_MS = 2_000;
    /**
     * Each takes a thread till it ends
     */
    private static final int MAX_ASKED = 3;
    /**
     * The lookups' threads. Daemons: none keeps the app's process up.
     */
    private static final ExecutorService sLookups = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "SystemDns lookup");
        thread.setDaemon(true);
        return thread;
    });
    static final SystemDns INSTANCE = new SystemDns(Dns.SYSTEM, SystemDns::getActiveNetwork, KEEP_MS, ASK_AGAIN_MS);

    interface NetworkSource {
        /**
         * The network the lookups go out on, null for none, or not known
         */
        @Nullable
        Object get();
    }

    private static final class Answer {
        final List<InetAddress> addresses;
        @Nullable
        final Object network;
        final long expiresAtMs;

        Answer(List<InetAddress> addresses, @Nullable Object network, long expiresAtMs) {
            this.addresses = addresses;
            this.network = network;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final Dns mSystem;
    private final NetworkSource mNetworks;
    private final long mKeepMs;
    private final long mAskAgainMs;
    /**
     * By name: a failure isn't kept
     */
    private final Map<String, Answer> mAnswers = new HashMap<>();
    /**
     * By name: the one going, which the lookups of the name meanwhile wait for
     */
    private final Map<String, Query> mQueries = new HashMap<>();

    @VisibleForTesting
    SystemDns(Dns system, NetworkSource networks, long keepMs, long askAgainMs) {
        mSystem = system;
        mNetworks = networks;
        mKeepMs = keepMs;
        mAskAgainMs = askAgainMs;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        Object network = mNetworks.get();
        Query query;

        synchronized (mAnswers) {
            Answer answer = mAnswers.get(hostname);

            if (answer != null) {
                if (nowMs() < answer.expiresAtMs && isSame(network, answer.network)) {
                    return new ArrayList<>(answer.addresses);
                }

                mAnswers.remove(hostname);
            }

            query = mQueries.get(hostname);

            // One asked on another network may never be answered
            if (query == null || !isSame(network, query.mNetwork)) {
                query = new Query(hostname, network);
                mQueries.put(hostname, query);
            }
        }

        return query.await();
    }

    /**
     * Of a clock that's never set, unlike the system's
     */
    private static long nowMs() {
        return System.nanoTime() / 1_000_000;
    }

    private static boolean isSame(@Nullable Object network, @Nullable Object other) {
        return network == null ? other == null : network.equals(other);
    }

    /**
     * Kept before the lookups waiting for it are given it: one made meanwhile finds either
     */
    private void onEnded(Query query, @Nullable List<InetAddress> addresses) {
        synchronized (mAnswers) {
            if (mQueries.get(query.mHostname) == query) {
                mQueries.remove(query.mHostname);

                if (addresses != null && !addresses.isEmpty()) {
                    mAnswers.put(query.mHostname, new Answer(addresses, query.mNetwork, nowMs() + mKeepMs));
                }
            }
        }
    }

    @Nullable
    private static Object getActiveNetwork() {
        Context context = GlobalPreferences.context();

        if (context == null) {
            return null;
        }

        try {
            ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);

            return manager != null ? manager.getActiveNetwork() : null;
        } catch (RuntimeException e) { // e.g. a SecurityException of a vendor's build
            return null;
        }
    }

    /**
     * A name's lookups, the first and the ones asked again beside it
     */
    private final class Query {
        final String mHostname;
        @Nullable
        final Object mNetwork;
        private int mAsked;
        private long mAskedAtMs;
        private boolean mIsEnded;
        @Nullable
        private List<InetAddress> mAddresses;
        @Nullable
        private Throwable mError;

        Query(String hostname, @Nullable Object network) {
            mHostname = hostname;
            mNetwork = network;
        }

        /**
         * On a lookup's own thread. Not ended by its interruption, as the system's isn't.
         */
        synchronized List<InetAddress> await() throws UnknownHostException {
            boolean isInterrupted = false;

            try {
                while (!mIsEnded) {
                    long leftMs = mAsked > 0 ? mAskedAtMs + mAskAgainMs - nowMs() : 0;

                    if (leftMs <= 0 && mAsked < MAX_ASKED) {
                        ask();
                        continue;
                    }

                    try {
                        // 0: till one ends
                        wait(mAsked < MAX_ASKED ? leftMs : 0);
                    } catch (InterruptedException e) {
                        isInterrupted = true;
                    }
                }
            } finally {
                if (isInterrupted) {
                    Thread.currentThread().interrupt();
                }
            }

            if (mAddresses != null) {
                return new ArrayList<>(mAddresses);
            }

            // Its own for each lookup: OkHttp adds to the ones it's given
            UnknownHostException error = new UnknownHostException(mError != null ? mError.getMessage() : mHostname);
            error.initCause(mError);
            throw error;
        }

        private void ask() {
            mAsked++;
            mAskedAtMs = nowMs();

            try {
                sLookups.execute(this::run);
            } catch (RuntimeException | OutOfMemoryError e) {
                // No thread for it (e.g. out of memory): the ones going are waited for, and without one it failed
                if (mAsked == 1) {
                    end(null, e);
                } else {
                    mAsked = MAX_ASKED;
                }
            }
        }

        private void run() {
            List<InetAddress> addresses = null;
            Throwable error = null;

            try {
                addresses = mSystem.lookup(mHostname);
            } catch (Throwable e) { // An UnknownHostException, or whatever a vendor's build throws: the lookups' failure, not a crash
                error = e;
            }

            end(addresses, error);
        }

        private void end(@Nullable List<InetAddress> addresses, @Nullable Throwable error) {
            onEnded(this, addresses);

            synchronized (this) {
                // The first that ends
                if (!mIsEnded) {
                    mAddresses = addresses;
                    mError = error;
                    mIsEnded = true;
                    notifyAll();
                }
            }
        }
    }
}
