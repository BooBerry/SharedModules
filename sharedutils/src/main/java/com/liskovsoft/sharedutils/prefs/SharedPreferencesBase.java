package com.liskovsoft.sharedutils.prefs;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import com.liskovsoft.sharedutils.helpers.FileHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

public class SharedPreferencesBase {
    private static final String TAG = SharedPreferencesBase.class.getSimpleName();
    private static final long PREF_MAX_SIZE_MB = 5;
    /**
     * Of a file that's there and can't be read (see getData)
     */
    private static final int READ_ATTEMPTS = 3;
    private static final long READ_AGAIN_DELAY_MS = 20;
    /**
     * The data set on this thread is written on another (see writeInBackground)
     */
    private static final ThreadLocal<Boolean> sIsWritingInBackground = new ThreadLocal<>();
    /**
     * The preferences in use, whose changes are written in the background too (see awaitWrites). Guarded by itself.
     */
    private static final Set<SharedPreferences> sOpenedPrefs = Collections.newSetFromMap(new WeakHashMap<>());
    private final SharedPreferences mPrefs;
    private Context mContext;
    // Guarded by itself: some data is written off the main thread
    private final Map<String, Integer> mDataHashes = new HashMap<>();

    public SharedPreferencesBase(Context context, String prefName) {
        this(context, prefName, -1, false);
    }

    public SharedPreferencesBase(Context context, String prefName, boolean limitMaxSize) {
        this(context, prefName, -1, limitMaxSize);
    }

    public SharedPreferencesBase(Context context, String prefName, int defValResId) {
        this(context, prefName, defValResId, false);
    }

    public SharedPreferencesBase(Context context) {
        this(context, null, -1, false);
    }

    public SharedPreferencesBase(Context context, int defValResId) {
        this(context, null, defValResId, false);
    }

    public SharedPreferencesBase(Context context, String prefName, int defValResId, boolean limitMaxSize) {
        if (limitMaxSize) {
            limitMaxSize(context, prefName);
        }

        setContext(context);

        if (prefName != null) {
            mPrefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE);
        } else {
            prefName = context.getPackageName() + "_preferences";
            mPrefs = PreferenceManager.getDefaultSharedPreferences(context);
        }

        synchronized (sOpenedPrefs) {
            sOpenedPrefs.add(mPrefs);
        }

        // XML preference defaults are not supported for custom-named SharedPreferences. Use explicit code-based initialization instead.
        //if (defValResId != -1) {
        //    try {
        //        PreferenceManager.setDefaultValues(context, prefName, Context.MODE_PRIVATE, defValResId, true);
        //    } catch (NoSuchMethodError e) {
        //        // NoSuchMethodError: No interface method putBoolean in class SharedPreferences$Editor (Android 7.0)
        //        e.printStackTrace();
        //    }
        //}
    }

    /**
     * Delete prefs which size exceeds a limit to prevent unconditional behavior
     */
    private void limitMaxSize(Context context, String prefName) {
        File sharedPrefs = new File(context.getApplicationInfo().dataDir, "shared_prefs" + "/" + prefName + ".xml");

        if (sharedPrefs.exists() && sharedPrefs.isFile()) {
            long sizeMB = sharedPrefs.length() / 1024 / 1024;

            if (sizeMB > PREF_MAX_SIZE_MB) {
                Log.e(TAG, "Shared preference max size exceeded. Deleting...");
                sharedPrefs.delete();
            }
        }
    }

    @Nullable
    public Context getContext() {
        return mContext;
    }

    private void setContext(Context context) {
        if (context != null) {
            mContext = context.getApplicationContext();
        }
    }

    public void putLong(String key, long val) {
        mPrefs.edit()
                .putLong(key, val)
                .apply();
    }

    public long getLong(String key, long defVal) {
        return mPrefs.getLong(key, defVal);
    }

    public void putInt(String key, int val) {
        mPrefs.edit()
                .putInt(key, val)
                .apply();
    }

    public int getInt(String key, int defVal) {
        return mPrefs.getInt(key, defVal);
    }

    public void putBoolean(String key, boolean val) {
        mPrefs.edit()
                .putBoolean(key, val)
                .apply();
    }

    public boolean getBoolean(String key, boolean defVal) {
        return mPrefs.getBoolean(key, defVal);
    }

    public void putString(String key, String  val) {
        mPrefs.edit()
                .putString(key, val)
                .apply();
    }

    public String getString(String key, String defVal) {
        return mPrefs.getString(key, defVal);
    }

    public void clear() {
        mPrefs.edit()
                .clear()
                .apply();
    }

    @Nullable
    protected String getPrefsDir() {
        return null;
    }

    /**
     * Runs the saves on the caller's thread, and writes the data they set (see setData) on another, each file's newest once: a write
     * waits for the disk (the file is synced, see FileHelpers.stringToFileAtomic), and on a box with slow storage the main thread waited
     * for one till the app was called not responding (electriceel W1PJ6SBR #23, the player's settings saved: an ANR). Till it's written,
     * the data is read as set (see getData). Before the files are read or written other than through these, see awaitWrites.
     */
    public static void writeInBackground(Runnable saves) {
        Boolean wasWritingInBackground = sIsWritingInBackground.get();
        sIsWritingInBackground.set(true);

        try {
            saves.run();
        } finally {
            sIsWritingInBackground.set(wasWritingInBackground);
        }
    }

    /**
     * Waits till the data set inside writeInBackground, and the preferences put, are on the disk: before the files are read as files
     * (e.g. by a sync, or copied), or replaced (e.g. by a restore), which a write landing after would undo, and before the app exits,
     * which ends the ones going on
     */
    public static void awaitWrites() {
        BackgroundDataWrites.await(Long.MAX_VALUE);

        List<SharedPreferences> openedPrefs;

        synchronized (sOpenedPrefs) {
            openedPrefs = new ArrayList<>(sOpenedPrefs);
        }

        // A commit with nothing in it waits for the changes applied before it, and writes nothing when there are none
        for (SharedPreferences prefs : openedPrefs) {
            prefs.edit().commit();
        }
    }

    /**
     * Null when nothing is saved, and when what's saved can't be read, after a few tries (see readData)
     */
    final public String getData(String key) {
        for (int attempt = 1; ; attempt++) {
            try {
                return readData(key);
            } catch (IOException e) {
                Log.e(TAG, "Can't read %s, attempt %s: %s", key, attempt, e.getMessage());
            }

            if (attempt == READ_ATTEMPTS) {
                return null;
            }

            try {
                Thread.sleep(READ_AGAIN_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /**
     * Null only when nothing is saved: data that's there and can't be read (e.g. too many files are open) is an error. Taken for nothing
     * saved, it'd be the defaults for the rest of the run, and a save of them would replace it. Tried once.
     */
    @Nullable
    final public String readData(String key) throws IOException {
        // Don't sync hash here. Hashes won't match.
        File source = getStorageFile(key);
        // Set, and still to be written (see writeInBackground)
        String data = BackgroundDataWrites.getPending(source);

        if (data == null) {
            data = FileHelpers.readFileContents(source);
        }

        // Migrate to plain files
        if (data == null) {
            data = getString(key, null);
            putString(key, null);
            setData(key, data);
        }

        return data;
    }

    /**
     * The data as it's stored, not decoded: big data can be decoded in parts, at once
     */
    @Nullable
    final public byte[] getDataBytes(String key) {
        File source = getStorageFile(key);
        // Set, and still to be written (see writeInBackground)
        String pending = BackgroundDataWrites.getPending(source);

        if (pending != null) {
            return pending.getBytes(Charset.forName("UTF-8"));
        }

        byte[] bytes = FileHelpers.getFileBytes(source);

        if (bytes == null) {
            String data = getData(key); // moves the data from the prefs to a file, as there's none yet

            return data != null ? data.getBytes(Charset.forName("UTF-8")) : null;
        }

        return bytes;
    }

    final public void setData(String key, String data) {
        if (checkData(key, data)) {
            File destination = getStorageFile(key);

            if (Boolean.TRUE.equals(sIsWritingInBackground.get())) {
                BackgroundDataWrites.writeLater(destination, data);
            } else {
                // Some data is written off the main thread, and the app can finish before such a write does
                BackgroundDataWrites.writeNow(destination, data);
            }
        }
    }

    /**
     * Data set that isn't on the disk yet (see writeInBackground), not empty: one of a new key has no file before it's written
     */
    final public boolean hasPendingData(String key) {
        String pending = BackgroundDataWrites.getPending(getStorageFile(key));

        return pending != null && !pending.isEmpty();
    }

    private File getStorageFile(String key) {
        String prefsDir = getPrefsDir();

        if (prefsDir == null) {
            throw new IllegalStateException(TAG + ": getPrefsDir() cannot be null. Probably, you forgot to override it.");
        }

        if (key == null) {
            return null;
        }

        return new File(FileHelpers.getFilesDir(getContext()), prefsDir + "/" + key);
    }

    /**
     * Check that the data has been modified.
     */
    private boolean checkData(String key, String data) {
        // Outside the lock: a big string takes a while to hash
        int newHashCode = data != null ? data.hashCode() : -1;

        synchronized (mDataHashes) {
            Integer oldHashCode = mDataHashes.get(key);

            if (oldHashCode != null && oldHashCode == newHashCode) {
                return false;
            }

            mDataHashes.put(key, newHashCode);
        }

        return true;
    }
}
