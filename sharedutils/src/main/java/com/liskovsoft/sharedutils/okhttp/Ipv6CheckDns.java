package com.liskovsoft.sharedutils.okhttp;

import androidx.annotation.NonNull;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.prefs.GlobalPreferences;
import okhttp3.Dns;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests IPv6 once an app run, with the first lookup that has IPv6 addresses: a connect to the first of them.
 * When it doesn't connect, the lookups give IPv4 only till the app restarts.<br/>
 * The setting is read at each lookup (see GlobalPreferences.isIpv6TestEnabled), so switching it applies without a restart. Turned off,
 * what the test found is forgotten: on again, IPv6 is tested again.<br/>
 * An IPv6 address that goes nowhere (e.g. the Android emulator's, a broken router's) costs a connect timeout per address otherwise,
 * and OkHttp tries the IPv6 ones first once the IPv4 ones of a host are postponed: a call cancelled on a new connection marks its route failed.
 */
final class Ipv6CheckDns implements Dns {
    private static final String TAG = Ipv6CheckDns.class.getSimpleName();
    private static final int TEST_TIMEOUT_MS = 1_500;
    private static final int TEST_PORT = 443;
    private static final Object sLock = new Object();
    // Null till tested
    private static volatile Boolean sIsIpv6Working;
    private final Dns mDelegate;

    Ipv6CheckDns(Dns delegate) {
        mDelegate = delegate;
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
        List<InetAddress> addresses = withoutFilterAnswers(mDelegate.lookup(hostname));

        if (!isEnabled()) {
            return addresses;
        }

        InetAddress ipv6Address = null;
        List<InetAddress> ipv4Addresses = new ArrayList<>();

        for (InetAddress address : addresses) {
            if (address instanceof Inet4Address) {
                ipv4Addresses.add(address);
            } else if (ipv6Address == null && address instanceof Inet6Address) {
                ipv6Address = address;
            }
        }

        // Nothing to test, or nothing else to try
        if (ipv6Address == null || ipv4Addresses.isEmpty() || isIpv6Working(ipv6Address)) {
            return addresses;
        }

        return ipv4Addresses;
    }

    /**
     * The answer without the addresses a filtering DNS gives for a name it blocks, the unspecified ("::", "0.0.0.0") and loopback ones (see
     * DnsCheck#isFilters), when it has another one: whatever the test, the connections go to an address that can answer, and the errors
     * name its failure, not the sinkhole's. The Changhong's DNS answered "::" beside each googlevideo host's IPv4 address, with the test
     * off: every connect went to "::" first, refused at once, and an error read "Failed to connect to …/[::]:443", "localhost …
     * ECONNREFUSED", where the IPv4 attempt had timed out (0HSR38HD #10). Kept when they're all there is: the connect fails as it would.
     */
    static List<InetAddress> withoutFilterAnswers(List<InetAddress> addresses) {
        List<InetAddress> result = null;

        for (int i = 0; i < addresses.size(); i++) {
            InetAddress address = addresses.get(i);
            boolean isFilters = address.isAnyLocalAddress() || address.isLoopbackAddress();

            if (isFilters && result == null) {
                result = new ArrayList<>(addresses.subList(0, i));
            } else if (!isFilters && result != null) {
                result.add(address);
            }
        }

        return result == null || result.isEmpty() ? addresses : result;
    }

    /**
     * The test is on and IPv6 didn't connect: the lookups give IPv4 only
     */
    static boolean isIpv6Disabled() {
        return Boolean.FALSE.equals(sIsIpv6Working) && isEnabled();
    }

    /**
     * What the test found: null till it ran, and while it's off (the lookups give IPv6 then)
     */
    static Boolean getIpv6Working() {
        return isEnabled() ? sIsIpv6Working : null;
    }

    /**
     * What the test found is forgotten: the next lookup with the test on tests again. Not under the lock: a test that runs holds it for
     * up to TEST_TIMEOUT_MS, and this is called on the main thread (see #isIpv6Working for that test's answer).
     */
    static void clearAnswer() {
        sIsIpv6Working = null;
    }

    private static boolean isEnabled() {
        GlobalPreferences prefs = GlobalPreferences.sInstance;

        return prefs != null && prefs.isIpv6TestEnabled();
    }

    private static boolean isIpv6Working(InetAddress address) {
        Boolean isWorking = sIsIpv6Working;

        if (isWorking != null) {
            return isWorking;
        }

        // The other lookups wait for the test, rather than try IPv6 meanwhile
        synchronized (sLock) {
            isWorking = sIsIpv6Working;

            if (isWorking == null) {
                isWorking = canConnect(address);
                sIsIpv6Working = isWorking;

                // Turned off while it ran: its answer came after it was cleared
                if (!isEnabled()) {
                    clearAnswer();
                }

                Log.d(TAG, isWorking ? "IPv6 works" : "IPv6 doesn't connect: IPv4 only till the app restarts");
            }

            // Not the field: it may be cleared meanwhile (see #clearAnswer)
            return isWorking;
        }
    }

    private static boolean canConnect(InetAddress address) {
        Socket socket = new Socket();

        try {
            socket.connect(new InetSocketAddress(address, TEST_PORT), TEST_TIMEOUT_MS);
            return true;
        } catch (IOException e) {
            return false;
        } finally {
            try {
                socket.close();
            } catch (IOException e) {
                // Nothing to do
            }
        }
    }
}
