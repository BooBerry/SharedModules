package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * When a download is cut: one connection is judged by its own pace, the connections that took the rest over by theirs (see
 * DownloadManager#readRestInParallel)
 */
public class DownloadManagerCutTest {
    private static final long MINUTE_MS = 60_000;
    private static final long KB = 1024;

    @Test
    public void aDownloadUnderAMinuteIsNeverCut() {
        assertNull(DownloadManager.describeCut(MINUTE_MS, 0));
    }

    @Test
    public void oneConnectionThatCrawlsIsCutAfterAMinute() {
        assertEquals("25 KB/s or less after 61 s", DownloadManager.describeCut(61_000, 61 * 20 * KB));
        assertNull(DownloadManager.describeCut(61_000, 61 * 26 * KB));
    }

    @Test
    public void theConnectionsPaceIsTheirOwnNotTheOneConnectionsMinute() {
        // 80 s in, 20 s of connections: not judged yet, whatever they read
        assertNull(DownloadManager.describeParallelCut(80_000, 20_000, 0));
        // 61 s of connections at 20 KB/s: cut, with the time they had
        assertEquals("25 KB/s or less after 61 s", DownloadManager.describeParallelCut(121_000, 61_000, 61 * 20 * KB));
        // The same time at 300 KB/s goes on
        assertNull(DownloadManager.describeParallelCut(121_000, 61_000, 61 * 300 * KB));
    }

    @Test
    public void theWholeDownloadIsCutAtFifteenMinutesWhateverItsPace() {
        assertEquals("not done after 15 min", DownloadManager.describeParallelCut(15 * MINUTE_MS + 1, 14 * MINUTE_MS, 14 * 60 * 900 * KB));
        assertNull(DownloadManager.describeParallelCut(15 * MINUTE_MS, 14 * MINUTE_MS, 14 * 60 * 900 * KB));
    }
}
