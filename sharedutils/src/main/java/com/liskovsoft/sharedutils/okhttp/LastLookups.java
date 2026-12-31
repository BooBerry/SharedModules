package com.liskovsoft.sharedutils.okhttp;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The names the app's client looked up lately, and whether each had an address: when one fails, whether the others resolved tells a DNS
 * that leaves one name out from one that gives nothing. 2G9BKN2J #1: www.youtube.com had no address behind a VPN in Russia, and only the
 * submission having arrived told that the DNS worked for another name. Not the player's Cronet requests, which have a DNS of their own.
 */
public final class LastLookups {
    private static final int MAX_NAMES = 24;
    /**
     * By name, the last looked up last
     */
    private static final Map<String, Lookup> sLookups = new LinkedHashMap<>();

    public static final class Lookup {
        public final String hostname;
        /**
         * It gave an address that isn't a filter's (see DnsCheck)
         */
        public final boolean isResolved;
        final long timeMs = nowMs();

        Lookup(String hostname, boolean isResolved) {
            this.hostname = hostname;
            this.isResolved = isResolved;
        }

        public long getAgoMs() {
            return Math.max(0, nowMs() - timeMs);
        }
    }

    private LastLookups() {
    }

    /**
     * On any thread
     */
    static void onLookup(@NonNull String hostname, boolean isResolved) {
        synchronized (sLookups) {
            sLookups.remove(hostname);

            if (sLookups.size() >= MAX_NAMES) {
                sLookups.remove(sLookups.keySet().iterator().next());
            }

            sLookups.put(hostname, new Lookup(hostname, isResolved));
        }
    }

    /**
     * Each name's last lookup within the time, the newest first
     */
    @NonNull
    public static List<Lookup> getWithin(long timeMs) {
        List<Lookup> result = new ArrayList<>();

        synchronized (sLookups) {
            for (Lookup lookup : sLookups.values()) {
                if (lookup.getAgoMs() <= timeMs) {
                    result.add(0, lookup);
                }
            }
        }

        return result;
    }

    /**
     * Of a clock that's never set, unlike the system's
     */
    private static long nowMs() {
        return System.nanoTime() / 1_000_000;
    }
}
