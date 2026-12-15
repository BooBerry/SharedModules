package com.liskovsoft.sharedutils.prefs;

import androidx.annotation.Nullable;

import com.liskovsoft.sharedutils.helpers.FileHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The data files written on a thread of their own (see SharedPreferencesBase#writeInBackground): one at a time, in the order given, each
 * file's newest data only. Till it's on the disk, a file's data is read from here (see SharedPreferencesBase#getData). A write on the
 * caller's thread (see #writeNow) comes after the one of the file going on, and instead of one still to come: the newest data wins.
 */
final class BackgroundDataWrites {
    private static final String TAG = BackgroundDataWrites.class.getSimpleName();
    /**
     * The data still to write of each file, by its path. Guarded by itself.
     */
    private static final Map<String, Pending> sPending = new HashMap<>();
    /**
     * Held while a file is written, by its path. Guarded by itself.
     */
    private static final Map<String, Object> sFileLocks = new HashMap<>();
    private static final ExecutorService sWriter = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "data-writes");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * An exit (Runtime.exit, e.g. electriceel's own after it saved the settings, see its Utils.forceFinishTheApp) waits for the writes given
     * before it, however long they take: they were on the main thread before, ahead of the exit, and one cut short at 3 s on a slow
     * disk lost the setting just changed.
     */
    static {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> await(Long.MAX_VALUE)));
    }

    /**
     * One give of data to write later: told apart from another by reference, whatever its data
     */
    private static final class Pending {
        private final String mData;

        private Pending(String data) {
            mData = data;
        }
    }

    private BackgroundDataWrites() {
    }

    /**
     * Written on the writer's thread: the data given last before its turn
     */
    static void writeLater(@Nullable File file, @Nullable String data) {
        // As FileHelpers.stringToFileAtomic: nothing to write
        if (file == null || data == null) {
            return;
        }

        synchronized (sPending) {
            sPending.put(file.getPath(), new Pending(data));
        }

        sWriter.execute(() -> writePending(file));
    }

    /**
     * Written on the caller's thread, after a write of the file going on: the data given to write later before it isn't written
     * after it. Till it's on the disk, that data is still read (see getPending): not the older data of the file.
     */
    static void writeNow(@Nullable File file, @Nullable String data) {
        // As FileHelpers.stringToFileAtomic: nothing written, so the data given before is still to write
        if (file == null || data == null) {
            return;
        }

        String path = file.getPath();

        synchronized (getLock(file)) {
            Pending before;

            synchronized (sPending) {
                before = sPending.get(path);
            }

            FileHelpers.stringToFileAtomic(data, file);

            synchronized (sPending) {
                // Not data given while it was written: that one is newer, and its own write follows
                if (sPending.get(path) == before) {
                    sPending.remove(path);
                }
            }
        }
    }

    /**
     * The data given to write later that isn't on the disk yet, null when there's none
     */
    @Nullable
    static String getPending(@Nullable File file) {
        if (file == null) {
            return null;
        }

        synchronized (sPending) {
            Pending pending = sPending.get(file.getPath());

            return pending != null ? pending.mData : null;
        }
    }

    /**
     * Waits for the writes given before, up to the time
     *
     * @return false when they aren't all done
     */
    static boolean await(long timeoutMs) {
        // After every write given before: there's one thread
        Future<?> done = sWriter.submit(() -> {});

        try {
            done.get(timeoutMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            Log.e(TAG, "The data writes aren't done: %s", e.toString());
        }

        return false;
    }

    private static void writePending(File file) {
        String path = file.getPath();

        synchronized (getLock(file)) {
            Pending pending;

            synchronized (sPending) {
                pending = sPending.get(path);
            }

            // Written already: by the write of newer data given before this one's turn, or by one on another thread (see writeNow)
            if (pending == null) {
                return;
            }

            FileHelpers.stringToFileAtomic(pending.mData, file);

            synchronized (sPending) {
                // Not newer data given meanwhile: its own write follows
                if (sPending.get(path) == pending) {
                    sPending.remove(path);
                }
            }
        }
    }

    private static Object getLock(File file) {
        synchronized (sFileLocks) {
            Object lock = sFileLocks.get(file.getPath());

            if (lock == null) {
                lock = new Object();
                sFileLocks.put(file.getPath(), lock);
            }

            return lock;
        }
    }
}
