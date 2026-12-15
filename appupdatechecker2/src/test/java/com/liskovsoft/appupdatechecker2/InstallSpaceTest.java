package com.liskovsoft.appupdatechecker2;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Whether there's room for the update (see InstallSpace), from the numbers measured on 2026-12-14 with 32.80.9.5's armeabi-v7a apk
 * (43,095,571 bytes, 21,068,332 of armeabi-v7a libraries): on Android_TV_11 (x86, none of its libraries count) it failed to install
 * at 375 MiB free and went through at 385; on the onn 4K Pro (Android 14) it failed at 560.3 and 595.3 MiB and went through at 615.4
 */
public class InstallSpaceTest {
    private static final long MIB = 1024 * 1024;
    private static final long APK = 43_095_571;
    private static final long LIBS = 21_068_332;
    /**
     * Of Android_TV_11
     */
    private static final long DATA = 6_240_665_600L;
    /**
     * 5 % of DATA: what the system keeps free there
     */
    private static final long RESERVE = 312_033_280;
    /**
     * Of the onn 4K Pro: its reserve is 500 MiB
     */
    private static final long ONN_DATA = 26_473_472L * 1024;
    @Rule
    public TemporaryFolder mFolder = new TemporaryFolder();

    @Test
    public void theReserveIsFivePercentAtMost500MiB() {
        assertEquals(RESERVE, InstallSpace.reserveBytes(DATA, 30));
        assertEquals(500 * MIB, InstallSpace.reserveBytes(12L * 1024 * MIB, 30));
        assertEquals(500 * MIB, InstallSpace.reserveBytes(ONN_DATA, 34));
        // Android 7: 10 %
        assertEquals(400 * MIB, InstallSpace.reserveBytes(4000 * MIB, 25));
        assertEquals(500 * MIB, InstallSpace.reserveBytes(DATA, 25));
    }

    @Test
    public void theInstallTakesTwoCopiesOnAndroid8AndUp() {
        assertEquals(1, InstallSpace.installerCopies(25));
        assertEquals(2, InstallSpace.installerCopies(26));
        assertEquals(2, InstallSpace.installerCopies(30));
        assertEquals(2, InstallSpace.installerCopies(34));
    }

    /**
     * The measured threshold, no libraries for its x86: the reserve and 2 copies, 379.8 MiB free
     */
    @Test
    public void android11FailsAt375MiBAndInstallsAt385() {
        InstallSpace at375 = install(375 * MIB, DATA, RESERVE, 0, 30);
        assertTrue(at375.isShort());
        assertEquals(RESERVE + 2 * APK, at375.getNeededBytes());
        assertEquals(375 * MIB, at375.getFreeBytes());

        assertFalse(install(385 * MIB, DATA, RESERVE, 0, 30).isShort());
    }

    /**
     * The measured threshold with the armeabi-v7a libraries: the reserve, 2 copies and the libraries, 602.3 MiB free
     */
    @Test
    public void android14FailsAt595MiBAndInstallsAt615() {
        assertTrue(install(508 * MIB, ONN_DATA, 500 * MIB, LIBS, 34).isShort());
        assertTrue(install(560 * MIB, ONN_DATA, 500 * MIB, LIBS, 34).isShort());
        InstallSpace at595 = install(595 * MIB, ONN_DATA, 500 * MIB, LIBS, 34);
        assertTrue(at595.isShort());
        assertEquals(500 * MIB + 2 * APK + LIBS, at595.getNeededBytes());

        assertFalse(install(615 * MIB, ONN_DATA, 500 * MIB, LIBS, 34).isShort());
    }

    /**
     * SmartTube #6654: 37 MB free on a 12 GB Shield. Everything free is in the reserve (the system says 0), so what's needed is the
     * reserve, the copies and the libraries, the cache it would clear not known.
     */
    @Test
    public void theReportersShield() {
        long data = 12L * 1024 * MIB;
        InstallSpace space = InstallSpace.of(APK, 2, LIBS, new InstallSpace.Disk(37 * MIB, data, 0), 0, 30);

        assertTrue(space.isShort());
        assertEquals(500 * MIB + 2 * APK + LIBS, space.getNeededBytes());
    }

    /**
     * The cache the system would clear counts: its sum is above what's free less the reserve
     */
    @Test
    public void theCacheTheSystemWouldClearCounts() {
        long free = 340 * MIB;
        InstallSpace space = InstallSpace.of(APK, 2, 0, new InstallSpace.Disk(free, DATA, free - RESERVE + 100 * MIB), 0, 30);

        assertFalse(space.isShort());
        assertEquals(RESERVE + 2 * APK - 100 * MIB, space.getNeededBytes());
    }

    /**
     * Before the download: its copy as well, and the old apk it overwrites gives its space back
     */
    @Test
    public void aDownloadNeedsItsOwnCopyAndGetsTheOldApksSpace() {
        long free = 385 * MIB;
        InstallSpace.Disk disk = new InstallSpace.Disk(free, DATA, free - RESERVE);

        assertTrue(InstallSpace.of(APK, 3, 0, disk, 0, 30).isShort());
        InstallSpace overwriting = InstallSpace.of(APK, 3, 0, disk, APK, 30);
        assertFalse(overwriting.isShort());
        assertEquals(free + APK, overwriting.getFreeBytes());
    }

    /**
     * Android 7 can't be asked: what's free less a 10 % reserve
     */
    @Test
    public void android7IsEstimated() {
        long reserve = InstallSpace.reserveBytes(DATA, 25);
        InstallSpace at = InstallSpace.of(APK, 1, 0, new InstallSpace.Disk(reserve + APK, DATA, -1), 0, 25);

        assertFalse(at.isShort());
        assertEquals(-1, at.getAllocatableBytes());
        assertTrue(InstallSpace.of(APK, 1, 0, new InstallSpace.Disk(reserve + APK - 1, DATA, -1), 0, 25).isShort());
    }

    /**
     * The libraries of the device's ABI the apk has, the most preferred first, as the system picks them: an arm64 device installing
     * the armeabi-v7a apk counts its armeabi-v7a ones
     */
    @Test
    public void theLibrariesOfTheFirstAbiTheApkHas() throws IOException {
        File apk = mFolder.newFile("update.apk");

        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            put(zip, "classes.dex", 500);
            put(zip, "lib/armeabi-v7a/libone.so", 100);
            put(zip, "lib/armeabi-v7a/libtwo.so", 20);
            put(zip, "lib/x86/libone.so", 300);
            put(zip, "assets/lib/fake.so", 7);
        }

        assertEquals(120, InstallSpace.nativeLibBytes(apk, new String[] {"arm64-v8a", "armeabi-v7a", "armeabi"}));
        assertEquals(300, InstallSpace.nativeLibBytes(apk, new String[] {"x86", "armeabi-v7a"}));
        assertEquals(0, InstallSpace.nativeLibBytes(apk, new String[] {"arm64-v8a"}));
        assertEquals(0, InstallSpace.nativeLibBytes(new File(mFolder.getRoot(), "none.apk"), new String[] {"armeabi-v7a"}));
    }

    private static void put(ZipOutputStream zip, String name, int bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(new byte[bytes]);
        zip.closeEntry();
    }

    /**
     * No cache to clear: the system's sum is what's free less the reserve
     */
    private static InstallSpace install(long free, long data, long reserve, long libs, int sdkInt) {
        return InstallSpace.of(APK, InstallSpace.installerCopies(sdkInt), libs, new InstallSpace.Disk(free, data, free - reserve), 0,
                sdkInt);
    }
}
