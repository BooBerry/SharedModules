package com.liskovsoft.sharedutils.okhttp;

import org.junit.After;
import org.junit.Test;
import org.xbill.DNS.EDNSOption;
import org.xbill.DNS.Flags;
import org.xbill.DNS.Message;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.Section;
import org.xbill.DNS.TSIG;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The IPv6 probe ran at each lookup: where IPv6 goes nowhere, each new connection waited its 500 ms timeout (0.50-0.54 s of each lookup
 * on the emulator, 2026-11-15)
 */
public class PublicDnsResolverTest {
    /**
     * Longer than a busy computer holds up a server that answers at once
     */
    private static final long HEDGE_MS = 1_500;
    /**
     * Never gone by: only a failure is followed by the next server
     */
    private static final long NO_HEDGE_MS = 60_000;

    @After
    public void tearDown() {
        PublicDnsResolver.resetIpv6Probe(PublicDnsResolver.DEFAULT_PROBE);
    }

    @Test
    public void aRunProbesIpv6Once() throws Exception {
        CountingProbe probe = new CountingProbe(true);
        PublicDnsResolver.resetIpv6Probe(probe);

        assertTrue(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::1")));
        assertTrue(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::2")));
        assertTrue(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::3")));

        assertEquals(1, probe.count.get());
    }

    @Test
    public void anUnreachableIpv6IsntProbedAgain() throws Exception {
        CountingProbe probe = new CountingProbe(false);
        PublicDnsResolver.resetIpv6Probe(probe);

        assertFalse(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::1")));
        assertFalse(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::2")));

        assertEquals(1, probe.count.get());
    }

    /**
     * A host without IPv6 addresses says nothing of IPv6: the probe waits for one that has
     */
    @Test
    public void aLookupWithoutIpv6DoesntProbe() throws Exception {
        CountingProbe probe = new CountingProbe(true);
        PublicDnsResolver.resetIpv6Probe(probe);

        assertFalse(PublicDnsResolver.isIpv6Reachable(Collections.emptyList()));
        assertEquals(0, probe.count.get());

        assertTrue(PublicDnsResolver.isIpv6Reachable(ipv6("2001:db8::1")));
        assertEquals(1, probe.count.get());
    }

    /**
     * A seek's audio and video connections look up at once: one probe, the other waits for it
     */
    @Test
    public void lookupsAtOnceShareOneProbe() throws Exception {
        CountDownLatch probing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger count = new AtomicInteger();
        PublicDnsResolver.resetIpv6Probe(address -> {
            count.incrementAndGet();
            probing.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        });
        List<InetAddress> addresses = ipv6("2001:db8::1");
        AtomicBoolean first = new AtomicBoolean();
        AtomicBoolean second = new AtomicBoolean();
        Thread thread1 = new Thread(() -> first.set(PublicDnsResolver.isIpv6Reachable(addresses)));
        Thread thread2 = new Thread(() -> second.set(PublicDnsResolver.isIpv6Reachable(addresses)));

        thread1.start();
        assertTrue(probing.await(30, TimeUnit.SECONDS));
        thread2.start();
        release.countDown();
        thread1.join(30_000);
        thread2.join(30_000);

        assertEquals(1, count.get());
        assertTrue(first.get());
        assertTrue(second.get());
    }

    /**
     * A server that doesn't answer (e.g. an IPv4 one on an IPv6-only network) is followed by the next one, and the next lookups start
     * with the one that answered: each would wait for its timeout otherwise
     */
    @Test
    public void aServerThatFailsIsFollowedByTheNextFromThenOn() throws Exception {
        resetIpv6Probe(false);
        FakeServer failing = FakeServer.failing();
        FakeServer answering = FakeServer.answering("203.0.113.7");
        PublicDnsResolver resolver = new PublicDnsResolver(Arrays.asList(failing, answering), NO_HEDGE_MS);

        assertEquals(ipv4("203.0.113.7"), resolver.lookup(uniqueHost()));
        assertEquals(1, resolver.getAnsweringServer());
        int failedQueries = failing.queries;

        assertEquals(ipv4("203.0.113.7"), resolver.lookup(uniqueHost()));
        assertEquals(failedQueries, failing.queries);
    }

    /**
     * A server that doesn't answer is followed by the next once the hedge has gone by, not once its timeout has: three starts lost 2.5 s
     * each to one, and the next answered in ~40 ms (Z6R2NPPX). The next lookups start with the one that answered.
     */
    @Test
    public void aServerThatDoesntAnswerIsFollowedByTheNextAfterTheHedge() throws Exception {
        resetIpv6Probe(false);
        CountDownLatch release = new CountDownLatch(1);
        FakeServer silent = FakeServer.silent(release);
        FakeServer answering = FakeServer.answering("203.0.113.7");
        PublicDnsResolver resolver = new PublicDnsResolver(Arrays.asList(silent, answering), HEDGE_MS);

        try {
            long startMs = System.nanoTime() / 1_000_000;
            assertEquals(ipv4("203.0.113.7"), resolver.lookup(uniqueHost()));
            long tookMs = System.nanoTime() / 1_000_000 - startMs;

            assertTrue("took " + tookMs + " ms", tookMs >= HEDGE_MS && tookMs < FakeServer.SILENT_MS);
            assertEquals(1, resolver.getAnsweringServer());
            int silentQueries = silent.queries;

            assertEquals(ipv4("203.0.113.7"), resolver.lookup(uniqueHost()));
            assertEquals(silentQueries, silent.queries);
        } finally {
            release.countDown();
        }
    }

    /**
     * A start's video and audio connections look up one host at once: one query, the other lookup waits for its answer (93HXRTB5: 840
     * ms against 42 ms, each with its own query)
     */
    @Test
    public void lookupsOfOneNameAtOnceShareOneQuery() throws Exception {
        resetIpv6Probe(false);
        CountDownLatch release = new CountDownLatch(1);
        FakeServer server = FakeServer.answeringWhenReleased("203.0.113.7", release);
        PublicDnsResolver resolver = new PublicDnsResolver(Collections.singletonList(server), NO_HEDGE_MS);
        String host = uniqueHost();
        List<InetAddress> first = new ArrayList<>();
        List<InetAddress> second = new ArrayList<>();
        Thread thread1 = new Thread(() -> first.addAll(lookupQuietly(resolver, host)));
        Thread thread2 = new Thread(() -> second.addAll(lookupQuietly(resolver, host)));

        thread1.start();
        assertTrue(server.asked.await(30, TimeUnit.SECONDS));
        thread2.start();
        // Long enough for the second lookup's own query to have reached the server
        Thread.sleep(200);
        release.countDown();
        thread1.join(30_000);
        thread2.join(30_000);

        assertEquals(1, server.aQueries.get());
        assertEquals(ipv4("203.0.113.7"), first);
        assertEquals(ipv4("203.0.113.7"), second);
    }

    private static List<InetAddress> lookupQuietly(PublicDnsResolver resolver, String host) {
        try {
            return resolver.lookup(host);
        } catch (UnknownHostException e) {
            return Collections.emptyList();
        }
    }

    /**
     * A name without addresses of a type (e.g. no AAAA) has none on the other server either: asking it cost each such lookup another
     * round trip, one per server
     */
    @Test
    public void anAnswerWithoutAddressesIsntAskedAgain() throws Exception {
        resetIpv6Probe(false);
        FakeServer first = FakeServer.answering("203.0.113.7");
        FakeServer second = FakeServer.answering("203.0.113.8");
        PublicDnsResolver resolver = new PublicDnsResolver(Arrays.asList(first, second), NO_HEDGE_MS);

        assertEquals(ipv4("203.0.113.7"), resolver.lookup(uniqueHost()));
        assertEquals(0, second.queries);
        assertEquals(0, resolver.getAnsweringServer());
    }

    @Test
    public void aCustomServerIsAnIpv4AddressNotANameNorIpv6() {
        assertTrue(PublicDnsResolver.isIpv4Address("1.1.1.1"));
        assertTrue(PublicDnsResolver.isIpv4Address(" 9.9.9.9 "));
        assertFalse(PublicDnsResolver.isIpv4Address("2606:4700:4700::1111"));
        assertFalse(PublicDnsResolver.isIpv4Address("::ffff:1.1.1.1"));
        assertFalse(PublicDnsResolver.isIpv4Address("dns.google"));
        assertFalse(PublicDnsResolver.isIpv4Address("1.1.1"));
        assertFalse(PublicDnsResolver.isIpv4Address(""));
        assertFalse(PublicDnsResolver.isIpv4Address(null));

        assertNull(PublicDnsResolver.plain(Arrays.asList("dns.google", "")));
        assertNotNull(PublicDnsResolver.plain(Arrays.asList("dns.google", "8.8.8.8")));
    }

    /**
     * Unencrypted, it wouldn't be what DNS-over-HTTPS is chosen for
     */
    @Test
    public void aDohServerIsHttps() {
        assertTrue(PublicDnsResolver.isDohUrl("https://dns.example/dns-query"));
        assertFalse(PublicDnsResolver.isDohUrl("http://dns.example/dns-query"));
        assertFalse(PublicDnsResolver.isDohUrl("dns.example"));
        assertFalse(PublicDnsResolver.isDohUrl(null));

        assertNull(PublicDnsResolver.doh("http://dns.example/dns-query", Collections.emptyList()));
        assertNotNull(PublicDnsResolver.doh("https://dns.example/dns-query", Collections.emptyList()));
    }

    private static void resetIpv6Probe(boolean isReachable) {
        PublicDnsResolver.resetIpv6Probe(new CountingProbe(isReachable));
    }

    /**
     * dnsjava keeps the answers of every lookup: a name per test
     */
    private static String uniqueHost() {
        // Absolute: not tried in the host's search domains too
        return "host" + System.nanoTime() + ".example.";
    }

    private static List<InetAddress> ipv4(String literal) throws Exception {
        return Collections.singletonList(InetAddress.getByName(literal));
    }

    /**
     * An A address, and no AAAA one: a negative answer without an SOA, which dnsjava doesn't keep (with one, its cache would answer the
     * next server's lookup in its place)
     */
    private static final class FakeServer implements Resolver {
        /**
         * How long a silent one takes to time out
         */
        static final long SILENT_MS = 30_000;
        private final String mAddress;
        /**
         * Waited for before each answer, or its timeout when there's none: null, at once
         */
        private final CountDownLatch mRelease;
        volatile int queries;
        final AtomicInteger aQueries = new AtomicInteger();
        final CountDownLatch asked = new CountDownLatch(1);

        private FakeServer(String address, CountDownLatch release) {
            mAddress = address;
            mRelease = release;
        }

        static FakeServer failing() {
            return new FakeServer(null, null);
        }

        /**
         * Gives no answer till its timeout (SILENT_MS) or till released
         */
        static FakeServer silent(CountDownLatch release) {
            return new FakeServer(null, release);
        }

        static FakeServer answering(String address) {
            return new FakeServer(address, null);
        }

        /**
         * Answers A once released, AAAA at once
         */
        static FakeServer answeringWhenReleased(String address, CountDownLatch release) {
            return new FakeServer(address, release);
        }

        @Override
        public Message send(Message query) throws IOException {
            queries++;
            boolean isA = query.getQuestion().getType() == Type.A;

            if (isA) {
                aQueries.incrementAndGet();
                asked.countDown();
            }

            if (mRelease != null && (isA || mAddress == null)) {
                try {
                    mRelease.await(SILENT_MS, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    throw new InterruptedIOException("Cancelled");
                }
            }

            if (mAddress == null) {
                throw new SocketTimeoutException("No answer");
            }

            try {
                if (query.getQuestion().getType() == Type.A) {
                    return OkHttpDohResolverTest.answer(query, mAddress, 300);
                }

                Message answer = new Message(query.getHeader().getID());
                answer.getHeader().setFlag(Flags.QR);
                answer.getHeader().setRcode(Rcode.NOERROR);
                answer.addRecord(query.getQuestion(), Section.QUESTION);
                return answer;
            } catch (Exception e) {
                throw new IOException(e);
            }
        }

        @Override
        public void setPort(int port) {
        }

        @Override
        public void setTCP(boolean flag) {
        }

        @Override
        public void setIgnoreTruncation(boolean flag) {
        }

        @Override
        public void setEDNS(int version, int payloadSize, int flags, List<EDNSOption> options) {
        }

        @Override
        public void setTSIGKey(TSIG key) {
        }

        @Override
        public void setTimeout(Duration timeout) {
        }
    }

    private static List<InetAddress> ipv6(String literal) throws Exception {
        List<InetAddress> result = new ArrayList<>();
        result.add(InetAddress.getByName(literal));
        return result;
    }

    private static final class CountingProbe implements PublicDnsResolver.Probe {
        private final boolean mResult;
        final AtomicInteger count = new AtomicInteger();

        CountingProbe(boolean result) {
            mResult = result;
        }

        @Override
        public boolean isReachable(InetAddress address) {
            count.incrementAndGet();
            return mResult;
        }
    }
}
