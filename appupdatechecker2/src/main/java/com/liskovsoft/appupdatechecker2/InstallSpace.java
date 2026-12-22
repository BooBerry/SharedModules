package com.liskovsoft.appupdatechecker2;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;

import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.annotation.WorkerThread;

import java.io.File;
import java.io.IOException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Whether the device's storage (/data) has room for the update: its download, then what the system's install takes. The installer
 * doesn't say why it failed: SmartTube #6654, a Shield with 37 MB free got "App not installed", as for a broken apk.<br/>
 * Each step must leave the system's low-storage reserve free (5 % of /data, at most 500 MiB), and the install takes 2 copies of the
 * apk and its native libraries:<br/>
 * - Android 11 (Android_TV_11, 2026-12-14, a 41.1 MiB apk on 5.81 GiB of /data, the reserve 297.6 MiB): the installer copies the apk
 * to a file of its own before it asks, then into the install session. It failed at 375 MiB free and went through at 385, the reserve
 * and 2 copies being 379.8 MiB; the emulator's x86 had none of the apk's libraries.<br/>
 * - Android 14 (the onn 4K Pro, 2026-12-14, 25.2 GiB of /data, the reserve 500 MiB): the installer writes the apk into the session at
 * once, then its commit checks the room for the installed size, the apk and its libraries for the device's ABI (20.1 MiB of
 * armeabi-v7a ones), though both are written already. It failed at 560.3 and 595.3 MiB free ("INSTALL_FAILED_INSUFFICIENT_STORAGE:
 * Failed to override installation location") and went through at 615.4, the reserve, 2 copies and the libraries being 602.3 MiB.<br/>
 * The system's own sum of the room is {@link StorageManager#getAllocatableBytes}: what's free and the other apps' cache it would
 * clear, less the reserve.
 */
public final class InstallSpace {
    private static final long MIB = 1024 * 1024;
    private static final long MAX_RESERVE_BYTES = 500 * MIB;
    @Nullable
    private static Disk sTestDisk;
    private final long mApkBytes;
    private final int mCopies;
    private final long mLibBytes;
    private final long mFreeBytes;
    private final long mAllocatableBytes;
    private final long mTotalBytes;
    private final long mNeededBytes;
    private final boolean mIsShort;

    /**
     * What the storage has, as the system tells it
     */
    public static final class Disk {
        /**
         * What an app can write: File#getUsableSpace
         */
        final long freeBytes;
        final long totalBytes;
        /**
         * StorageManager#getAllocatableBytes (Android 8+), -1 when not known
         */
        final long allocatableBytes;

        public Disk(long freeBytes, long totalBytes, long allocatableBytes) {
            this.freeBytes = freeBytes;
            this.totalBytes = totalBytes;
            this.allocatableBytes = allocatableBytes;
        }
    }

    private InstallSpace(long apkBytes, int copies, long libBytes, long freeBytes, long allocatableBytes, long totalBytes,
                         long neededBytes, boolean isShort) {
        mApkBytes = apkBytes;
        mCopies = copies;
        mLibBytes = libBytes;
        mFreeBytes = freeBytes;
        mAllocatableBytes = allocatableBytes;
        mTotalBytes = totalBytes;
        mNeededBytes = neededBytes;
        mIsShort = isShort;
    }

    /**
     * For the apk downloaded, of that size: the installer's copies (see #installerCopies) and its native libraries (see
     * #nativeLibBytes). Null when the storage can't be read. Asks the system's storage service: not on the main thread.
     */
    @Nullable
    @WorkerThread
    public static InstallSpace forInstall(Context context, long apkBytes, long libBytes) {
        Disk disk = readDisk(context);

        return disk != null ? of(apkBytes, installerCopies(Build.VERSION.SDK_INT), libBytes, disk, 0, Build.VERSION.SDK_INT) : null;
    }

    /**
     * For the apk about to be downloaded, of that size: its download and the installer's copies. Its libraries aren't known before it
     * is: the check before the install counts them. Null when the storage can't be read. Asks the system's storage service: not on
     * the main thread.
     *
     * @param freedBytes of the file the download overwrites, 0 for none: its space comes back as the download begins
     */
    @Nullable
    @WorkerThread
    public static InstallSpace forDownload(Context context, long apkBytes, long freedBytes) {
        Disk disk = readDisk(context);

        return disk != null ?
                of(apkBytes, installerCopies(Build.VERSION.SDK_INT) + 1, 0, disk, freedBytes, Build.VERSION.SDK_INT) : null;
    }

    /**
     * The copies of the apk the install takes (see the class): 2 on Android 8 and up. Android 7 isn't measured: 1, the copy the
     * system's check of the space counts, so a refusal there is one the installer would have made.
     */
    @VisibleForTesting
    static int installerCopies(int sdkInt) {
        return sdkInt >= 26 ? 2 : 1;
    }

    /**
     * Of the apk's native libraries for the device's ABI, the first of abis it has any for, as the system picks them: the installed
     * size the system checks the room for counts them, though they stay in the apk. 0 for none, or when the apk can't be read. Reads
     * the apk's entries: not on the main thread.
     *
     * @param abis the device's, most preferred first (Build#SUPPORTED_ABIS)
     */
    @WorkerThread
    public static long nativeLibBytes(File apk, String[] abis) {
        Map<String, Long> bytesByAbi = new HashMap<>();

        try (ZipFile zip = new ZipFile(apk)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();

            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                // lib/<abi>/<name>.so
                int abiEnd = name.startsWith("lib/") && name.endsWith(".so") ? name.indexOf('/', 4) : -1;

                if (abiEnd > 4) {
                    String abi = name.substring(4, abiEnd);
                    Long bytes = bytesByAbi.get(abi);
                    bytesByAbi.put(abi, (bytes != null ? bytes : 0) + Math.max(0, entry.getSize()));
                }
            }
        } catch (IOException | RuntimeException e) {
            return 0;
        }

        for (String abi : abis) {
            Long bytes = bytesByAbi.get(abi);

            if (bytes != null) {
                return bytes;
            }
        }

        return 0;
    }

    /**
     * The space the system keeps free, which an install can't use (StorageManager#getStorageLowBytes): 5 % of /data on Android 8 and
     * up, 10 % on 7, at most 500 MiB
     */
    @VisibleForTesting
    static long reserveBytes(long totalBytes, int sdkInt) {
        return Math.min(totalBytes * (sdkInt >= 26 ? 5 : 10) / 100, MAX_RESERVE_BYTES);
    }

    /**
     * @param copies     of the apk to be written
     * @param libBytes   of its native libraries, counted by the install too (see #nativeLibBytes)
     * @param freedBytes given back before they're written (see #forDownload)
     */
    @VisibleForTesting
    static InstallSpace of(long apkBytes, int copies, long libBytes, Disk disk, long freedBytes, int sdkInt) {
        long needed = copies * apkBytes + libBytes;
        long free = disk.freeBytes + freedBytes;
        long reserve = reserveBytes(disk.totalBytes, sdkInt);
        // Below Android 8 the system can't be asked: what's free less the reserve, without the cache it would clear
        long allocatable = disk.allocatableBytes >= 0 ? disk.allocatableBytes + freedBytes : Math.max(0, free - reserve);
        // As the user sees it (Settings - Storage): the free space it takes. Of the system's sum when it has one; when it's 0, all that
        // was free went into the reserve, and the cache it would clear isn't known: the reserve and what's needed.
        long neededFree = allocatable > 0 ? free + needed - allocatable : needed + reserve;

        return new InstallSpace(apkBytes, copies, libBytes, free, disk.allocatableBytes >= 0 ? allocatable : -1, disk.totalBytes,
                Math.max(neededFree, needed), allocatable < needed);
    }

    @Nullable
    private static Disk readDisk(Context context) {
        if (sTestDisk != null) {
            return sTestDisk;
        }

        // Its copy of the apk isn't used space: the next install gives it back
        SessionInstaller.dropUnconfirmed(context);

        try {
            File data = Environment.getDataDirectory();
            long allocatable = -1;

            if (Build.VERSION.SDK_INT >= 26) {
                StorageManager storage = context.getSystemService(StorageManager.class);

                if (storage != null) {
                    allocatable = storage.getAllocatableBytes(StorageManager.UUID_DEFAULT);
                }
            }

            long total = data.getTotalSpace();

            // 0 when it can't be read
            return total > 0 ? new Disk(data.getUsableSpace(), total, allocatable) : null;
        } catch (IOException | RuntimeException e) { // e.g. a vendor's storage service that fails
            return null;
        }
    }

    /**
     * The storage tests see, null for the device's
     */
    @VisibleForTesting
    public static void useForTesting(@Nullable Disk disk) {
        sTestDisk = disk;
    }

    /**
     * There's no room for it: the installer would fail ("App not installed")
     */
    public boolean isShort() {
        return mIsShort;
    }

    public long getApkBytes() {
        return mApkBytes;
    }

    /**
     * Of the apk to be written: the installer's, and the download when it's to come
     */
    public int getCopies() {
        return mCopies;
    }

    /**
     * Of the apk's native libraries the install counts (see #nativeLibBytes), 0 before its download
     */
    public long getLibBytes() {
        return mLibBytes;
    }

    /**
     * What an app can write on /data, with the space the download gives back (see #forDownload)
     */
    public long getFreeBytes() {
        return mFreeBytes;
    }

    /**
     * The system's sum of what can be written (StorageManager#getAllocatableBytes), with the space the download gives back; -1 below
     * Android 8
     */
    public long getAllocatableBytes() {
        return mAllocatableBytes;
    }

    /**
     * Of /data
     */
    public long getTotalBytes() {
        return mTotalBytes;
    }

    /**
     * The free space (see #getFreeBytes) it takes: the copies, the libraries and the system's reserve, less the cache the system would
     * clear
     */
    public long getNeededBytes() {
        return mNeededBytes;
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "%.1f MiB free, %.1f MiB needed for %d copies of a %.1f MiB apk and %.1f MiB of its libraries",
                (double) mFreeBytes / MIB, (double) mNeededBytes / MIB, mCopies, (double) mApkBytes / MIB, (double) mLibBytes / MIB);
    }
}
