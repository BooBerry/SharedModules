package com.liskovsoft.appupdatechecker2.other.downloadmanager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * electriceel F5D7BVNY #29, #42: an apk from github.com was cut at 1.0-2.4 MB after a minute at 16-21 KB/s, and each try began at
 * zero. What a cut download read is noted beside its file, for the next try of its URL to go on from.
 */
public class DownloadPartTest {
    private static final String URL = "https://github.com/cygnusx-1-org/electriceel/releases/download/32.97.1/app.apk";
    private static final String ETAG = "\"0x8DE3A6F0C1B2D34\"";
    private static final long TOTAL = 40_000_000;

    private File mFile;

    @Before
    public void setUp() throws IOException {
        mFile = File.createTempFile("downloadpart", ".apk");
        Files.write(mFile.toPath(), new byte[1_433_600]);
    }

    @After
    public void tearDown() {
        DownloadPart.noteOf(mFile).delete();
        mFile.delete();
    }

    private static List<long[]> rest(long... bounds) {
        List<long[]> rest = new ArrayList<>();

        for (int i = 0; i < bounds.length; i += 2) {
            rest.add(new long[]{bounds[i], bounds[i + 1]});
        }

        return rest;
    }

    @Test
    public void aCutDownloadsPartIsReadBackAsItWasNoted() {
        assertTrue(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(1_433_600, TOTAL)));

        DownloadPart part = DownloadPart.load(mFile);

        assertNotNull(part);
        assertEquals(URL, part.url);
        assertEquals(TOTAL, part.totalBytes);
        assertEquals(ETAG, part.validator);
        assertEquals(1, part.rest.size());
        assertArrayEquals(new long[]{1_433_600, TOTAL}, part.rest.get(0));
        assertEquals(1_433_600, part.getKeptBytes());
    }

    /**
     * Cut while several connections read (see RangeDownloader): each range not read yet is noted, the bytes between them kept
     */
    @Test
    public void aPartWithHolesKeepsEachRangeNotRead() throws IOException {
        Files.write(mFile.toPath(), new byte[30_000_000]);

        assertTrue(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(3_000_000, 10_000_000, 12_500_000, 20_000_000, 31_000_000, TOTAL)));

        DownloadPart part = DownloadPart.load(mFile);

        assertNotNull(part);
        assertEquals(3, part.rest.size());
        assertArrayEquals(new long[]{12_500_000, 20_000_000}, part.rest.get(1));
        assertEquals(TOTAL - 7_000_000 - 7_500_000 - 9_000_000, part.getKeptBytes());
    }

    /**
     * The room the rest of a part needs counts what it read only: its file is 31 MB long, and its holes hold nothing on the disk. A
     * file with no part holds its length.
     */
    @Test
    public void aPartHoldsTheBytesItReadNotItsLength() throws IOException {
        Files.write(mFile.toPath(), new byte[31_000_000]);

        assertEquals(31_000_000, DownloadPart.getHeldBytes(mFile));

        assertTrue(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(3_000_000, 10_000_000, 12_500_000, 20_000_000, 31_000_000, TOTAL)));

        assertEquals(31_000_000, mFile.length());
        assertEquals(3_000_000 + 2_500_000 + 11_000_000, DownloadPart.getHeldBytes(mFile));

        mFile.delete();

        assertEquals(0, DownloadPart.getHeldBytes(mFile));
    }

    @Test
    public void nothingIsKeptWithoutSomethingToTellTheServersFileBy() {
        assertFalse(DownloadPart.save(mFile, URL, TOTAL, null, rest(1_433_600, TOTAL)));

        assertNull(DownloadPart.load(mFile));
        assertFalse(DownloadPart.noteOf(mFile).exists());
    }

    @Test
    public void nothingIsKeptOfADownloadThatReadNothingOrAllOfIt() {
        assertFalse(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(0, TOTAL)));
        assertFalse(DownloadPart.save(mFile, URL, TOTAL, ETAG, Collections.emptyList()));

        assertNull(DownloadPart.load(mFile));
    }

    /**
     * A note the file doesn't go with (it was written over, cleared, or is shorter than what the note says was read) isn't gone on from
     */
    @Test
    public void aNoteTheFileDoesntGoWithIsNoPart() throws IOException {
        assertTrue(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(1_433_600, TOTAL)));

        Files.write(mFile.toPath(), new byte[1_000_000]);
        assertNull(DownloadPart.load(mFile));

        Files.write(mFile.toPath(), new byte[1_433_600]);
        assertNotNull(DownloadPart.load(mFile));

        assertTrue(mFile.delete());
        assertNull(DownloadPart.load(mFile));
    }

    @Test
    public void aNoteThatCantBeReadIsNoPart() throws IOException {
        for (String note : Arrays.asList("", "1\n" + URL + "\n", "2\n" + URL + "\n" + TOTAL + "\n" + ETAG + "\n1433600-" + TOTAL + "\n",
                "1\n" + URL + "\nmany\n" + ETAG + "\n1433600-" + TOTAL + "\n", "1\n" + URL + "\n" + TOTAL + "\n" + ETAG + "\n1433600\n",
                // Ranges out of order, and one past the file's end
                "1\n" + URL + "\n" + TOTAL + "\n" + ETAG + "\n5000000-6000000\n1433600-2000000\n",
                "1\n" + URL + "\n" + TOTAL + "\n" + ETAG + "\n1433600-" + (TOTAL + 1) + "\n")) {
            Files.write(DownloadPart.noteOf(mFile).toPath(), note.getBytes(StandardCharsets.UTF_8));

            assertNull(note, DownloadPart.load(mFile));
        }
    }

    @Test
    public void aDroppedNoteLeavesNoPart() {
        assertTrue(DownloadPart.save(mFile, URL, TOTAL, ETAG, rest(1_433_600, TOTAL)));

        DownloadPart.delete(mFile);

        assertNull(DownloadPart.load(mFile));
        assertTrue(mFile.exists());
    }

    /**
     * An If-Range takes a strong ETag or a date: a weak ETag would be answered with the whole file every time
     */
    @Test
    public void theServersFileIsToldByAStrongETagElseItsDate() {
        String date = "Tue, 15 Dec 2026 04:07:23 GMT";

        assertEquals(ETAG, DownloadPart.pickValidator(ETAG, date));
        assertEquals(date, DownloadPart.pickValidator("W/\"abc\"", date));
        assertEquals(date, DownloadPart.pickValidator(null, date));
        assertEquals(date, DownloadPart.pickValidator(" ", " " + date + " "));
        assertNull(DownloadPart.pickValidator("W/\"abc\"", null));
        assertNull(DownloadPart.pickValidator(null, ""));
    }
}
